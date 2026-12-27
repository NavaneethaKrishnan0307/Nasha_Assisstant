#pragma once

#include "esp_err.h"

namespace nasha::http {

esp_err_t startServer();
void stopServer();

}  // namespace nasha::http
