/*
 * ============================================================
 *  ESP32 SmartHome Firmware (Tối ưu cho người mới bắt đầu)
 *  Dự án: SmartHome-dev
 *
 *  TÍNH NĂNG CHÍNH:
 *  1. Tự động kết nối WiFi.
 *  2. Tự động lấy "Device Tokens" từ WebApp (không cần copy bằng tay).
 *  3. Điều khiển 4 thiết bị qua MQTT (ThingsBoard).
 *  4. Gửi dữ liệu cảm biến định kỳ.
 * ============================================================
 */

#include <WiFi.h>
#include <HTTPClient.h>
#include <PubSubClient.h>
#include <DHT.h>
#include <ESP32Servo.h>
#include <ArduinoJson.h>
#include <Audio.h>
// ===============================================================
//                     1. CẤU HÌNH WIFI (BẮT BUỘC)
// ===============================================================
const char *WIFI_SSID = "ACTVN-TA1";    // <-- ĐỔI TÊN WIFI CỦA BẠN
const char *WIFI_PASSWORD = "12345679"; // <-- ĐỔI MẬT KHẨU WIFI

// ===============================================================
//                     2. CẤU HÌNH WEBAPP (BẮT BUỘC)
// ===============================================================
// Thay địa chỉ IP dưới đây bằng IP máy tính chạy WebApp của bạn
// Bạn có thể xem IP bằng cách gõ 'ipconfig' trong CMD trên Windows
const char *WEB_SERVER_URL = "http://172.16.6.221:5000";

// ===============================================================
//                     3. CẤU HÌNH THINGSBOARD
// ===============================================================
const char *TB_SERVER = "demo.thingsboard.io";
const int TB_PORT = 1883;

// ===============================================================
//          DỮ LIỆU TOKEN (SẼ ĐƯỢC TỰ ĐỘNG CẬP NHẬT)
// ===============================================================
String tokenLight = "";
String tokenDoorLock = "";
String tokenTemp = "";
String tokenMotion = "";

// ===============================================================
//                     4. CẤU HÌNH PHẦN CỨNG (GPIO)
// ===============================================================
#define DHT_PIN 18
#define PIR_PIN 4
#define SERVO_PIN 17
#define LED_PIN 2
// --- I2S SPEAKER (MAX98357A) ---
#define I2S_SPK_DIN 21
#define I2S_SPK_LRC 22
#define I2S_SPK_BCLK 23

#define DHT_TYPE DHT22

#define LED_CHANNEL 0
#define LED_FREQ 5000
#define LED_RESOLUTION 8

const bool LED_ACTIVE_LOW = false;
const bool SERVO_INVERTED = false;
const int INTERNAL_LED = 2;

// ===============================================================
//                     BIẾN TOÀN CỤC
// ===============================================================
WiFiClient wifiClient;
PubSubClient mqtt(wifiClient);
DHT dht(DHT_PIN, DHT_TYPE);
Servo servo;
Audio audio; // Đối tượng xử lý loa

bool doorLocked = true;
bool ledOn = false;
int ledDim = 0;

unsigned long lastTelemetry = 0;
const unsigned long TELEMETRY_INTERVAL = 15000; // 15 giây (4 bước = 1 phút)
int telemetryStep = 0;

int currentRpcDevice = 0;
unsigned long lastMqttSwitch = 0;
const unsigned long MQTT_SWITCH_INTERVAL = 2000;

// ===============================================================
//                     KẾT NỐI WIFI
// ===============================================================
void setupWiFi()
{
  Serial.printf("\n[WiFi] Đang kết nối tới: %s\n", WIFI_SSID);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);

  while (WiFi.status() != WL_CONNECTED)
  {
    delay(500);
    Serial.print(".");
  }

  Serial.println("\n[WiFi] Đã kết nối!");
  Serial.print("[WiFi] Địa chỉ IP: ");
  Serial.println(WiFi.localIP());
  Serial.print("[WiFi] Địa chỉ MAC: ");
  Serial.println(WiFi.macAddress());
}

// ===============================================================
//              TỰ ĐỘNG LẤY CẤU HÌNH (PROVISIONING)
// ===============================================================
bool provisionDevice()
{
  if (WiFi.status() != WL_CONNECTED)
    return false;

  Serial.println("\n[Hệ thống] Đang kiểm tra thiết bị trên WebApp...");
  String url = String(WEB_SERVER_URL) + "/api/device/esp32/provision";

  HTTPClient http;
  http.begin(url);
  http.addHeader("Content-Type", "application/json");

  JsonDocument req;
  req["macAddress"] = WiFi.macAddress();
  String body;
  serializeJson(req, body);

  int httpCode = http.POST(body);
  if (httpCode == 200)
  {
    String payload = http.getString();
    JsonDocument doc;
    DeserializationError error = deserializeJson(doc, payload);
    if (error)
    {
      http.end();
      return false;
    }

    JsonArray devices = doc["devices"];
    if (devices.isNull())
      devices = doc["Devices"];
    if (devices.isNull())
    {
      http.end();
      return false;
    }

    int count = 0;
    for (JsonObject dev : devices)
    {
      String type = dev["type"].as<String>();
      if (type == "" || type == "null")
        type = dev["Type"].as<String>();
      String token = dev["deviceToken"].as<String>();
      if (token == "" || token == "null")
        token = dev["DeviceToken"].as<String>();

      if (type == "Light")
      {
        tokenLight = token;
        count++;
      }
      else if (type == "DoorLock")
      {
        tokenDoorLock = token;
        count++;
      }
      else if (type == "TemperatureHumiditySensor")
      {
        tokenTemp = token;
        count++;
      }
      else if (type == "MotionSensor")
      {
        tokenMotion = token;
        count++;
      }
    }
    http.end();
    return count > 0;
  }
  http.end();
  return false;
}

// ===============================================================
//                     ĐIỀU KHIỂN THIẾT BỊ
// ===============================================================
void playTTS(const char *text)
{
  String url = "https://translate.google.com/translate_tts?ie=UTF-8&tl=vi&client=tw-ob&q=";
  url += text;
  audio.connecttohost(url.c_str());
}

void setLed(bool on, bool silent = false)
{
  ledOn = on;
  int level = on ? HIGH : LOW;
  if (LED_ACTIVE_LOW)
    level = (level == HIGH) ? LOW : HIGH;
  digitalWrite(LED_PIN, level);
  ledDim = on ? 100 : 0;
  Serial.printf("[Hệ thống] Trạng thái đèn đổi thành: %s\n", on ? "BẬT" : "TẮT");
  if (!silent)
    playTTS(on ? "Đèn đã bật" : "Đèn đã tắt");
}

void setLedDim(int value)
{
  setLed(value > 0);
  ledDim = value;
}

void setDoorLock(bool lock, bool silent = false)
{
  doorLocked = lock;
  int angle = lock ? 90 : 0;
  if (SERVO_INVERTED)
    angle = 180 - angle;
  servo.write(angle);
  Serial.printf("[Hệ thống] Trạng thái cửa đổi thành: %s\n", lock ? "KHÓA" : "MỞ");
  if (!silent)
    playTTS(lock ? "Cửa đã khóa" : "Cửa đã mở");
}

// ===============================================================
//                     GỬI DỮ LIỆU TELEMETRY
// ===============================================================
void sendTelemetry(String token, String payload)
{
  if (token.length() == 0)
    return;
  String url = "http://" + String(TB_SERVER) + "/api/v1/" + token + "/telemetry";
  Serial.printf("[Telemetry] Sending to %s: %s\n", token.substring(0, 5).c_str(), payload.c_str());
  HTTPClient http;
  http.begin(url);
  http.setConnectTimeout(1000);
  http.setTimeout(1000);
  http.addHeader("Content-Type", "application/json");
  int httpCode = http.POST(payload);
  if (httpCode != 200)
  {
    Serial.printf("[Telemetry] FAILED: HTTP %d\n", httpCode);
  }
  http.end();
}

void sendTelemetryStep()
{
  switch (telemetryStep)
  {
  case 0:
    if (tokenLight.length() > 0)
      sendTelemetry(tokenLight, "{\"ledStatus\":" + String(ledOn ? "true" : "false") + ",\"ledDim\":" + String(ledDim) + "}");
    break;
  case 1:
    if (tokenDoorLock.length() > 0)
      sendTelemetry(tokenDoorLock, "{\"isLocked\":" + String(doorLocked ? "true" : "false") + "}");
    break;
  case 2:
    if (tokenTemp.length() > 0)
    {
      float t = dht.readTemperature();
      float h = dht.readHumidity();
      if (isnan(t) || isnan(h))
      {
        Serial.println("[Sensor] DHT Error: Failed to read!");
      }
      else
      {
        Serial.printf("[Sensor] DHT Read: Temp=%.1f C, Humid=%.1f %%\n", t, h);
        sendTelemetry(tokenTemp, "{\"temperature\":" + String(t, 1) + ",\"humidity\":" + String(h, 1) + "}");
      }
    }
    break;
  case 3:
    if (tokenMotion.length() > 0)
    {
      bool motion = digitalRead(PIR_PIN);
      Serial.printf("[Sensor] PIR Read: %s\n", motion ? "Detected" : "None");
      sendTelemetry(tokenMotion, "{\"motion\":" + String(motion ? "true" : "false") + "}");
    }
    break;
  }
  telemetryStep = (telemetryStep + 1) % 4;
}

// ===============================================================
//                     XỬ LÝ MQTT RPC
// ===============================================================
void handleRpc(String method, JsonVariant params, String requestId)
{
  JsonDocument res;
  if (method == "setLedStatus")
  {
    setLed(params.as<int>() == 1);
    res["ledStatus"] = ledOn;
  }
  else if (method == "setLedDim")
  {
    setLedDim(params.as<int>());
    res["ledDim"] = ledDim;
  }
  else if (method == "lock")
  {
    setDoorLock(true);
    res["isLocked"] = true;
  }
  else if (method == "unlock")
  {
    setDoorLock(false);
    res["isLocked"] = false;
  }

  String topic = "v1/devices/me/rpc/response/" + requestId;
  String resStr;
  serializeJson(res, resStr);
  mqtt.publish(topic.c_str(), resStr.c_str());
}

void mqttCallback(char *topic, byte *payload, unsigned int length)
{
  String p = "";
  for (int i = 0; i < length; i++)
    p += (char)payload[i];
  String t = String(topic);
  if (t.startsWith("v1/devices/me/rpc/request/"))
  {
    String reqId = t.substring(26);
    JsonDocument doc;
    if (deserializeJson(doc, p) == DeserializationError::Ok)
    {
      handleRpc(doc["method"].as<String>(), doc["params"], reqId);
    }
  }
}

// ===============================================================
//                     KHỞI TẠO (SETUP)
// ===============================================================
void setup()
{
  Serial.begin(115200);

  pinMode(PIR_PIN, INPUT);
  pinMode(LED_PIN, OUTPUT);

  Serial.println("\n--- HỆ THỐNG SMART HOME ĐANG KHỞI ĐỘNG ---");
  delay(1000);

  dht.begin();

  ESP32PWM::allocateTimer(0);
  servo.setPeriodHertz(50);
  servo.attach(SERVO_PIN, 500, 2400);

  setupWiFi();

  audio.setPinout(I2S_SPK_BCLK, I2S_SPK_LRC, I2S_SPK_DIN);
  audio.setVolume(21);

  provisionDevice();

  setLed(false, true);
  setDoorLock(true, true);

  mqtt.setServer(TB_SERVER, TB_PORT);
  mqtt.setCallback(mqttCallback);

  // Gửi telemetry ngay khi khởi động
  Serial.println("[Telemetry] Gửi dữ liệu ban đầu...");
  for (int i = 0; i < 4; i++)
  {
    sendTelemetryStep();
    delay(500);
  }
  Serial.println("[Telemetry] Đã gửi xong dữ liệu ban đầu.");
  lastTelemetry = millis();

  Serial.println("[Setup] Hoàn tất.");
}

// ===============================================================
//                     VÒNG LẶP CHÍNH (LOOP)
// ===============================================================
void loop()
{
  mqtt.loop();
  audio.loop();

  static unsigned long lastProv = 0;
  bool noToken = (tokenLight.length() == 0);

  if (noToken && millis() - lastProv > 15000)
  {
    lastProv = millis();
    provisionDevice();
  }

  if (noToken)
  {
    delay(1);
    return;
  }

  if (!mqtt.connected())
  {
    String clientId = "ESP32_" + String(WiFi.macAddress());
    if (mqtt.connect(clientId.c_str(), tokenLight.c_str(), NULL))
    {
      mqtt.subscribe("v1/devices/me/rpc/request/+");
    }
  }

  // Gửi telemetry định kỳ
  if (millis() - lastTelemetry > TELEMETRY_INTERVAL)
  {
    lastTelemetry = millis();
    sendTelemetryStep();
  }

  delay(1);
}
