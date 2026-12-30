/* Update of the bridge over WLAN (#70), see ota.c. */
#pragma once
#include "esp_app_desc.h"
#include "esp_http_server.h"

#define OTA_ID_LEN 8

esp_err_t ota_page(httpd_req_t *req);
esp_err_t ota_post(httpd_req_t *req);
void ota_confirm(void);
void ota_app_id(const esp_app_desc_t *d, char out[OTA_ID_LEN + 1]);

/* main.c */
int origin_ok(httpd_req_t *req);
int from_ap(httpd_req_t *req);
