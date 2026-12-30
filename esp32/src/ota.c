/*
 * Update of the bridge over WLAN (#70).
 *  - GET  /update      upload page, part of the firmware and independent of the web app
 *  - POST /api/update  firmware.bin as body, goes to the other app partition
 * Only over the access point (its password is the access protection) and not from foreign pages.
 * The image is checked before the first write (chip, project) and complete at the end (checksum, SHA-256).
 * The new app runs on trial: until a client reached /api/info over the access point, any restart goes back to
 * the old one (CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE).
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "esp_app_format.h"
#include "esp_image_format.h"
#include "esp_log.h"
#include "esp_ota_ops.h"
#include "esp_system.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "ota.h"

#define CHUNK 4096
#define TIMEOUTS 4  /* in a row, 5 s each */
#define DESC_AT (sizeof(esp_image_header_t) + sizeof(esp_image_segment_header_t))
#define HEAD_LEN (DESC_AT + sizeof(esp_app_desc_t))

static const char *TAG = "forge-ota";
extern const uint8_t page_start[] asm("_binary_update_html_start");
extern const uint8_t page_end[] asm("_binary_update_html_end");

void ota_app_id(const esp_app_desc_t *d, char out[OTA_ID_LEN + 1])
{
	for (int i = 0; i < OTA_ID_LEN / 2; i++)
		sprintf(out + 2 * i, "%02x", d->app_elf_sha256[i]);
}

void ota_confirm(void)
{
	static int done;
	esp_ota_img_states_t st;
	if (done)
		return;
	done = 1;
	if (esp_ota_get_state_partition(esp_ota_get_running_partition(), &st) == ESP_OK && st == ESP_OTA_IMG_PENDING_VERIFY) {
		ESP_LOGI(TAG, "new firmware confirmed");
		esp_ota_mark_app_valid_cancel_rollback();
	}
}

esp_err_t ota_page(httpd_req_t *req)
{
	httpd_resp_set_type(req, "text/html; charset=utf-8");
	httpd_resp_set_hdr(req, "Cache-Control", "no-store");
	return httpd_resp_send(req, (const char *)page_start, page_end - page_start);
}

/* Answers, then reads the rest of the body and closes the socket (ESP_FAIL). Closing with unread data resets
 * the connection, and the browser would not show the answer. */
static esp_err_t refuse(httpd_req_t *req, const char *status, const char *code)
{
	ESP_LOGW(TAG, "refused: %s", code);
	httpd_resp_set_status(req, status);
	httpd_resp_set_type(req, "text/plain");
	httpd_resp_sendstr(req, code);
	char sink[256];
	while (httpd_req_recv(req, sink, sizeof sink) > 0)
		;
	return ESP_FAIL;
}

/* reads up to len bytes and only returns less at the end of the body; < 0 = connection lost */
static int recv_all(httpd_req_t *req, char *buf, int len)
{
	int n = 0, waits = 0;
	while (n < len) {
		int got = httpd_req_recv(req, buf + n, len - n);
		if (got == HTTPD_SOCK_ERR_TIMEOUT && ++waits < TIMEOUTS)
			continue;
		if (got < 0)
			return -1;
		if (got == 0)
			break;
		waits = 0;
		n += got;
	}
	return n;
}

/* NULL = an image of this bridge for this chip */
static const char *check_head(const char *buf)
{
	esp_image_header_t h;
	esp_app_desc_t d;
	memcpy(&h, buf, sizeof h);
	memcpy(&d, buf + DESC_AT, sizeof d);
	if (h.magic != ESP_IMAGE_HEADER_MAGIC || d.magic_word != ESP_APP_DESC_MAGIC_WORD)
		return "no-image";
	if (h.chip_id != CONFIG_IDF_FIRMWARE_CHIP_ID)
		return "wrong-chip";
	if (strncmp(d.project_name, esp_app_get_description()->project_name, sizeof d.project_name) != 0)
		return "wrong-project";
	return NULL;
}

static void restart_task(void *arg)
{
	(void)arg;
	vTaskDelay(pdMS_TO_TICKS(1000));  /* let the answer out */
	esp_restart();
}

esp_err_t ota_post(httpd_req_t *req)
{
	if (!from_ap(req))
		return refuse(req, "403 Forbidden", "ap-only");
	if (!origin_ok(req))
		return refuse(req, "403 Forbidden", "foreign-origin");
	const esp_partition_t *part = esp_ota_get_next_update_partition(NULL);
	if (!part)
		return refuse(req, "500 Internal Server Error", "no-partition");
	if (req->content_len < HEAD_LEN)
		return refuse(req, "400 Bad Request", "no-image");
	if (req->content_len > part->size)
		return refuse(req, "413 Content Too Large", "too-large");
	ota_confirm();  /* esp_ota_begin refuses while the running app is on trial */

	char *buf = malloc(CHUNK);
	if (!buf)
		return refuse(req, "500 Internal Server Error", "no-memory");
	const char *err = NULL;
	char body[OTA_ID_LEN + 1];
	esp_ota_handle_t ota = 0;
	size_t left = req->content_len;
	int open = 0;
	while (left && !err) {
		int want = left < CHUNK ? (int)left : CHUNK;
		if (recv_all(req, buf, want) != want) {
			err = "connection-lost";
			break;
		}
		if (!open) {
			if ((err = check_head(buf)) != NULL)
				break;
			ota_app_id((const esp_app_desc_t *)(buf + DESC_AT), body);
			/* erases sector by sector while writing, not everything at once */
			if (esp_ota_begin(part, OTA_WITH_SEQUENTIAL_WRITES, &ota) != ESP_OK) {
				err = "flash";
				break;
			}
			open = 1;
			ESP_LOGI(TAG, "%u bytes to %s", (unsigned)left, part->label);
		}
		if (esp_ota_write(ota, buf, want) != ESP_OK)
			err = "flash";
		left -= want;
	}
	free(buf);
	if (err) {
		if (open)
			esp_ota_abort(ota);
		return refuse(req, strcmp(err, "flash") ? "400 Bad Request" : "500 Internal Server Error", err);
	}
	if (esp_ota_end(ota) != ESP_OK)  /* checksum and SHA-256 of the whole image */
		return refuse(req, "400 Bad Request", "damaged");
	if (esp_ota_set_boot_partition(part) != ESP_OK)
		return refuse(req, "500 Internal Server Error", "flash");
	ESP_LOGI(TAG, "image %s ok, restart", body);
	httpd_resp_set_type(req, "text/plain");
	esp_err_t e = httpd_resp_sendstr(req, body);
	xTaskCreate(restart_task, "restart", 2048, NULL, 5, NULL);
	return e;
}
