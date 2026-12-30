/*
 * Forge DSP bridge for an ESP32 at the RS485 master port (socket 1) of a Forge DSP.
 *  - WLAN access point (and optionally a station in an existing WLAN)
 *  - GET /          the web app (gzip, embedded in the firmware)
 *  - GET /api/info  {"bridge":"forge-dsp",...}: lets the app detect the bridge
 *  - GET /update    page for the update over WLAN, POST /api/update takes the image (ota.c)
 *  - WS  /ws        text frames -> UART (one protocol line each); every line from the
 *                   Forge -> text frame to all connected clients
 * UART: 38400 8N1 to a 3.3 V full-duplex transceiver (MAX3490 class), wiring in
 * docs/hardware-esp32.md.
 */
#include <string.h>
#include <unistd.h>
#include "bootloader_random.h"
#include "driver/uart.h"
#include "esp_event.h"
#include "esp_http_server.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_netif.h"
#include "esp_random.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "lwip/sockets.h"
#include "nvs_flash.h"
#include "ota.h"

#define UART_PORT UART_NUM_1
#define FORGE_LINE_MAX 512  /* lines from the Forge */
/* lines to the Forge: its command buffer takes 127 bytes including CR LF (iface.c of the firmware);
 * a longer line arrived cut and was run without an error (gui-ng#35) */
#define FORGE_CMD_MAX 127
#define MAX_CLIENTS 4
#define TX_QUEUE 16

static const char *TAG = "forge-bridge";
extern const uint8_t web_start[] asm("_binary_index_html_gz_start");
extern const uint8_t web_end[] asm("_binary_index_html_gz_end");

static httpd_handle_t server;
static int clients[MAX_CLIENTS];
static SemaphoreHandle_t clients_lock;
/* a line to the Forge; the httpd task only queues it, uart_tx_task writes (#35: uart_write_bytes blocked
 * the httpd task up to ~0.5 s with a full TX buffer and held up pages and other clients) */
struct tx_line {
	uint8_t len;
	uint8_t buf[FORGE_CMD_MAX];
};
static QueueHandle_t tx_queue;

/* --- access ------------------------------------------------------------------------- */

/* IPv4 address of the bridge this request came to, or of its peer (also as ::ffff:a.b.c.d); 0 = none */
static uint32_t sock_addr(httpd_req_t *req, int peer)
{
	struct sockaddr_storage a;
	socklen_t len = sizeof a;
	int fd = httpd_req_to_sockfd(req);
	if ((peer ? getpeername(fd, (struct sockaddr *)&a, &len) : getsockname(fd, (struct sockaddr *)&a, &len)) != 0)
		return 0;
	if (a.ss_family == AF_INET)
		return ((struct sockaddr_in *)&a)->sin_addr.s_addr;
#if CONFIG_LWIP_IPV6
	const struct sockaddr_in6 *a6 = (struct sockaddr_in6 *)&a;
	if (a.ss_family == AF_INET6 && IN6_IS_ADDR_V4MAPPED(&a6->sin6_addr)) {
		uint32_t v4;
		memcpy(&v4, &a6->sin6_addr.s6_addr[12], 4);
		return v4;
	}
#endif
	return 0;
}

/* #57: a browser sends the origin of the page with every WebSocket handshake and POST. Only the page of the
 * bridge itself passes, i.e. http://<address of the bridge>. Compared with the address of the socket and not
 * with the Host header: a foreign name that points to the bridge (DNS rebinding) has a matching Host.
 * No Origin = not a browser, passes. */
int origin_ok(httpd_req_t *req)
{
	char got[40], want[40];
	if (httpd_req_get_hdr_value_len(req, "Origin") == 0)
		return 1;
	if (httpd_req_get_hdr_value_str(req, "Origin", got, sizeof got) != ESP_OK)
		return 0;  /* longer than any address of the bridge */
	const esp_ip4_addr_t ip = {.addr = sock_addr(req, 0)};
	snprintf(want, sizeof want, "http://" IPSTR, IP2STR(&ip));
	return ip.addr != 0 && strcmp(got, want) == 0;
}

/* The request came over the access point of the bridge, so the client knows its password. The address alone
 * is not enough: lwIP also takes packets for the access point address from the other WLAN. The peer must be
 * in the network of the access point (answers go there), and the other WLAN must not use the same one. */
int from_ap(httpd_req_t *req)
{
	esp_netif_ip_info_t ap, sta;
	esp_netif_t *n = esp_netif_get_handle_from_ifkey("WIFI_AP_DEF");
	if (!n || esp_netif_get_ip_info(n, &ap) != ESP_OK || ap.ip.addr == 0)
		return 0;
	if (sock_addr(req, 0) != ap.ip.addr || ((sock_addr(req, 1) ^ ap.ip.addr) & ap.netmask.addr))
		return 0;
	n = esp_netif_get_handle_from_ifkey("WIFI_STA_DEF");
	if (n && esp_netif_get_ip_info(n, &sta) == ESP_OK && sta.ip.addr
	    && !((sta.ip.addr ^ ap.ip.addr) & sta.netmask.addr & ap.netmask.addr))
		return 0;
	return 1;
}

/* --- WebSocket clients ------------------------------------------------------------- */

/* 1 = taken, 0 = no slot free (the caller refuses the connection instead of keeping a client that never
 * gets an answer, #35) */
static int client_add(int fd)
{
	int ok = 0;
	xSemaphoreTake(clients_lock, portMAX_DELAY);
	for (int i = 0; i < MAX_CLIENTS && !ok; i++)
		if (clients[i] == fd)
			ok = 1;
	for (int i = 0; i < MAX_CLIENTS && !ok; i++)
		if (clients[i] < 0) {
			clients[i] = fd;
			ok = 1;
		}
	xSemaphoreGive(clients_lock);
	return ok;
}

static int client_slot_free(void)
{
	int ok = 0;
	xSemaphoreTake(clients_lock, portMAX_DELAY);
	for (int i = 0; i < MAX_CLIENTS; i++)
		ok |= clients[i] < 0;
	xSemaphoreGive(clients_lock);
	return ok;
}

static void client_remove(int fd)
{
	xSemaphoreTake(clients_lock, portMAX_DELAY);
	for (int i = 0; i < MAX_CLIENTS; i++)
		if (clients[i] == fd)
			clients[i] = -1;
	xSemaphoreGive(clients_lock);
}

/* every closed socket (close frame, timeout, dropped WLAN) frees its slot (#35: before, only a failed
 * send did, and four dead clients locked out every new one) */
static void on_close(httpd_handle_t hd, int fd)
{
	(void)hd;
	client_remove(fd);
	close(fd);
}

static void send_text(httpd_req_t *req, const char *text)
{
	httpd_ws_frame_t f = {.type = HTTPD_WS_TYPE_TEXT, .payload = (uint8_t *)text, .len = strlen(text), .final = true};
	httpd_ws_send_frame(req, &f);
}

static void broadcast(const char *line, size_t len)
{
	httpd_ws_frame_t f = {.type = HTTPD_WS_TYPE_TEXT, .payload = (uint8_t *)line, .len = len, .final = true};
	xSemaphoreTake(clients_lock, portMAX_DELAY);
	for (int i = 0; i < MAX_CLIENTS; i++) {
		if (clients[i] < 0)
			continue;
		if (httpd_ws_get_fd_info(server, clients[i]) != HTTPD_WS_CLIENT_WEBSOCKET
		    || httpd_ws_send_frame_async(server, clients[i], &f) != ESP_OK)
			clients[i] = -1;  /* gone */
	}
	xSemaphoreGive(clients_lock);
}

/* --- HTTP -------------------------------------------------------------------------- */

static esp_err_t get_index(httpd_req_t *req)
{
	httpd_resp_set_type(req, "text/html; charset=utf-8");
	httpd_resp_set_hdr(req, "Content-Encoding", "gzip");
	httpd_resp_set_hdr(req, "Cache-Control", "no-cache");
	return httpd_resp_send(req, (const char *)web_start, web_end - web_start);
}

static esp_err_t get_info(httpd_req_t *req)
{
	char body[128], app[OTA_ID_LEN + 1];
	if (from_ap(req))
		ota_confirm();  /* reachable over the access point, so another update is possible too */
	ota_app_id(esp_app_get_description(), app);
	snprintf(body, sizeof body, "{\"bridge\":\"forge-dsp\",\"baud\":%d,\"app\":\"%s\"}", CONFIG_FORGE_UART_BAUD, app);
	httpd_resp_set_type(req, "application/json");
	return httpd_resp_sendstr(req, body);
}

/* before the handshake; ESP_FAIL closes the socket */
static esp_err_t ws_accept(httpd_req_t *req)
{
	if (!origin_ok(req)) {
		ESP_LOGW(TAG, "WebSocket from a foreign page refused");
		httpd_resp_send_err(req, HTTPD_403_FORBIDDEN, "foreign origin");
		return ESP_FAIL;
	}
	if (!client_slot_free()) {
		ESP_LOGW(TAG, "all %d WebSocket slots taken, connection refused", MAX_CLIENTS);
		httpd_resp_set_status(req, "503 Service Unavailable");
		httpd_resp_sendstr(req, "all slots taken");
		return ESP_FAIL;
	}
	return ESP_OK;
}

/* after the handshake. Since ESP-IDF 6.0.1 the handler itself only gets frames, not the handshake: without
 * this callback no client had a slot and none got an answer of the Forge. */
static esp_err_t ws_open(httpd_req_t *req)
{
	return client_add(httpd_req_to_sockfd(req)) ? ESP_OK : ESP_FAIL;
}

static esp_err_t ws_handler(httpd_req_t *req)
{
	if (req->method == HTTP_GET)  /* a plain request; the handshake goes to ws_accept and ws_open */
		return httpd_resp_send_err(req, HTTPD_400_BAD_REQUEST, "WebSocket only");
	httpd_ws_frame_t f = {.type = HTTPD_WS_TYPE_TEXT};
	esp_err_t e = httpd_ws_recv_frame(req, &f, 0);  /* length only */
	if (e != ESP_OK)
		return e;
	if (f.type == HTTPD_WS_TYPE_CLOSE) {
		client_remove(httpd_req_to_sockfd(req));
		return ESP_OK;
	}
	if (f.type != HTTPD_WS_TYPE_TEXT || f.len == 0)
		return ESP_OK;
	uint8_t buf[FORGE_LINE_MAX + 2];
	if (f.len > FORGE_LINE_MAX) {  /* refuse and close: the frame is not read */
		send_text(req, "! bridge: line longer than 127 bytes, not sent");
		return ESP_FAIL;
	}
	f.payload = buf;
	if ((e = httpd_ws_recv_frame(req, &f, f.len)) != ESP_OK)
		return e;
	size_t n = f.len;
	while (n && (buf[n - 1] == '\n' || buf[n - 1] == '\r'))
		n--;
	if (n + 2 > FORGE_CMD_MAX) {
		send_text(req, "! bridge: line longer than 127 bytes, not sent");
		return ESP_OK;
	}
	struct tx_line l = {.len = (uint8_t)(n + 2)};
	memcpy(l.buf, buf, n);
	l.buf[n] = '\r';  /* the Forge ends a line at LF */
	l.buf[n + 1] = '\n';
	if (xQueueSend(tx_queue, &l, 0) != pdTRUE)
		send_text(req, "! bridge: send queue full, line not sent");
	return ESP_OK;
}

static void start_http(void)
{
	httpd_config_t cfg = HTTPD_DEFAULT_CONFIG();
	cfg.max_open_sockets = MAX_CLIENTS + 3;
	cfg.close_fn = on_close;
	cfg.stack_size = 6144;  /* the check of an uploaded image runs in this task */
	cfg.lru_purge_enable = true;  /* a page request still gets a socket when dead ones linger */
	ESP_ERROR_CHECK(httpd_start(&server, &cfg));
	static const httpd_uri_t uris[] = {
		{.uri = "/update", .method = HTTP_GET, .handler = ota_page},
		{.uri = "/api/update", .method = HTTP_POST, .handler = ota_post},
		{.uri = "/", .method = HTTP_GET, .handler = get_index},
		{.uri = "/index.html", .method = HTTP_GET, .handler = get_index},
		{.uri = "/api/info", .method = HTTP_GET, .handler = get_info},
		{.uri = "/ws", .method = HTTP_GET, .handler = ws_handler, .is_websocket = true,
		 .ws_pre_handshake_cb = ws_accept, .ws_post_handshake_cb = ws_open},
	};
	for (size_t i = 0; i < sizeof uris / sizeof uris[0]; i++)
		httpd_register_uri_handler(server, &uris[i]);
}

/* --- UART -------------------------------------------------------------------------- */

static void uart_task(void *arg)
{
	(void)arg;
	static char line[FORGE_LINE_MAX + 1];
	size_t n = 0;
	uint8_t chunk[128];
	for (;;) {
		int got = uart_read_bytes(UART_PORT, chunk, sizeof chunk, pdMS_TO_TICKS(50));
		for (int i = 0; i < got; i++) {
			if (n < FORGE_LINE_MAX)
				line[n++] = (char)chunk[i];
			if (chunk[i] == '\n' || n == FORGE_LINE_MAX) {
				broadcast(line, n);
				n = 0;
			}
		}
	}
}

static void uart_tx_task(void *arg)
{
	(void)arg;
	struct tx_line l;
	for (;;)
		if (xQueueReceive(tx_queue, &l, portMAX_DELAY) == pdTRUE)
			uart_write_bytes(UART_PORT, l.buf, l.len);
}

static void start_uart(void)
{
	const uart_config_t c = {
		.baud_rate = CONFIG_FORGE_UART_BAUD,
		.data_bits = UART_DATA_8_BITS,
		.parity = UART_PARITY_DISABLE,
		.stop_bits = UART_STOP_BITS_1,
		.flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
		.source_clk = UART_SCLK_DEFAULT,
	};
	ESP_ERROR_CHECK(uart_driver_install(UART_PORT, 2048, 2048, 0, NULL, 0));
	ESP_ERROR_CHECK(uart_param_config(UART_PORT, &c));
	ESP_ERROR_CHECK(uart_set_pin(UART_PORT, CONFIG_FORGE_UART_TX_GPIO, CONFIG_FORGE_UART_RX_GPIO,
	                             UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE));
	tx_queue = xQueueCreate(TX_QUEUE, sizeof(struct tx_line));
	xTaskCreate(uart_task, "uart", 4096, NULL, 10, NULL);
	xTaskCreate(uart_tx_task, "uart_tx", 3072, NULL, 9, NULL);
}

/* --- WLAN -------------------------------------------------------------------------- */

static void on_wifi(void *arg, esp_event_base_t base, int32_t id, void *data)
{
	(void)arg;
	(void)data;
	if (base == WIFI_EVENT && (id == WIFI_EVENT_STA_START || id == WIFI_EVENT_STA_DISCONNECTED))
		esp_wifi_connect();
	else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP)
		ESP_LOGI(TAG, "station: " IPSTR, IP2STR(&((ip_event_got_ip_t *)data)->ip_info.ip));
}

/* #57: the password of the access point. Set in menuconfig, or made at random on the first start and kept in
 * NVS. Not derived from the MAC: the access point sends that in every beacon, and the rule would be public. */
#define AP_PW_LEN 12
#define AP_PW_OLD "forge-dsp-setup"  /* the published default until 1.9; an old sdkconfig still contains it */
_Static_assert(sizeof CONFIG_FORGE_AP_PASSWORD == 1
               || (sizeof CONFIG_FORGE_AP_PASSWORD >= 9 && sizeof CONFIG_FORGE_AP_PASSWORD <= 64),
               "access point password: 8 to 63 characters, or empty");

static void ap_password(char *pw, size_t size)
{
	if (CONFIG_FORGE_AP_PASSWORD[0] && strcmp(CONFIG_FORGE_AP_PASSWORD, AP_PW_OLD) != 0) {
		strlcpy(pw, CONFIG_FORGE_AP_PASSWORD, size);
		return;
	}
	nvs_handle_t h;
	ESP_ERROR_CHECK(nvs_open("bridge", NVS_READWRITE, &h));
	size_t len = size;
	if (nvs_get_str(h, "ap_pw", pw, &len) != ESP_OK || len != AP_PW_LEN + 1) {
		static const char abc[] = "abcdefghijkmnpqrstuvwxyz23456789";  /* 32, without l o 0 1 */
		_Static_assert(sizeof abc == 32 + 1, "a power of two, or the choice is uneven");
		uint8_t rnd[AP_PW_LEN];
		bootloader_random_enable();  /* entropy while the radio is still off */
		esp_fill_random(rnd, sizeof rnd);
		bootloader_random_disable();
		for (int i = 0; i < AP_PW_LEN; i++)
			pw[i] = abc[rnd[i] % 32];
		pw[AP_PW_LEN] = 0;
		ESP_ERROR_CHECK(nvs_set_str(h, "ap_pw", pw));
		ESP_ERROR_CHECK(nvs_commit(h));
	}
	nvs_close(h);
	ESP_LOGI(TAG, "access point password: %s", pw);  /* the serial console is the only place to read it */
}

static void start_wifi(void)
{
	ESP_ERROR_CHECK(esp_netif_init());
	ESP_ERROR_CHECK(esp_event_loop_create_default());
	esp_netif_create_default_wifi_ap();
	const int sta = strlen(CONFIG_FORGE_STA_SSID) > 0;
	if (sta)
		esp_netif_create_default_wifi_sta();
	wifi_init_config_t init = WIFI_INIT_CONFIG_DEFAULT();
	ESP_ERROR_CHECK(esp_wifi_init(&init));
	ESP_ERROR_CHECK(esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID, on_wifi, NULL));
	ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, on_wifi, NULL));

	wifi_config_t ap = {.ap = {.max_connection = MAX_CLIENTS, .authmode = WIFI_AUTH_WPA2_PSK}};
	strlcpy((char *)ap.ap.ssid, CONFIG_FORGE_AP_SSID, sizeof ap.ap.ssid);
	ap_password((char *)ap.ap.password, sizeof ap.ap.password);
	ESP_ERROR_CHECK(esp_wifi_set_mode(sta ? WIFI_MODE_APSTA : WIFI_MODE_AP));
	ESP_ERROR_CHECK(esp_wifi_set_config(WIFI_IF_AP, &ap));
	if (sta) {
		wifi_config_t st = {0};
		strlcpy((char *)st.sta.ssid, CONFIG_FORGE_STA_SSID, sizeof st.sta.ssid);
		strlcpy((char *)st.sta.password, CONFIG_FORGE_STA_PASSWORD, sizeof st.sta.password);
		ESP_ERROR_CHECK(esp_wifi_set_config(WIFI_IF_STA, &st));
	}
	ESP_ERROR_CHECK(esp_wifi_start());
	ESP_LOGI(TAG, "access point \"%s\", http://192.168.4.1/", CONFIG_FORGE_AP_SSID);
}

void app_main(void)
{
	esp_err_t e = nvs_flash_init();
	if (e == ESP_ERR_NVS_NO_FREE_PAGES || e == ESP_ERR_NVS_NEW_VERSION_FOUND) {
		ESP_ERROR_CHECK(nvs_flash_erase());
		e = nvs_flash_init();
	}
	ESP_ERROR_CHECK(e);
	for (int i = 0; i < MAX_CLIENTS; i++)
		clients[i] = -1;
	clients_lock = xSemaphoreCreateMutex();
	start_uart();
	start_wifi();
	start_http();
}
