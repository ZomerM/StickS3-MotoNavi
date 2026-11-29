#include <M5Unified.h>
#include <NimBLEDevice.h>

#define FW_VERSION          "v0.13.15"
#define SERVICE_UUID        "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define CHARACTERISTIC_UUID "beb5483e-36e1-4688-b7f5-ea07361b26a8"
#define STATUS_CHAR_UUID    "beb5483e-36e1-4688-b7f5-ea07361b26a9"

String dirCode = "S";
String distText = "-- м";
int currentSpeed = 0;
int speedLimit = 60;
String streetText = "Ожидание";
String trafficStatus = "NONE";

String lastRawData = "";
bool needRedraw = true;
bool needNotifyStatus = false;
bool playBeep = false;

bool isBleConnected = false;
bool lastBleConnected = false;

// Режимы темы: 0 = Светлая, 1 = Тёмная, 2 = Авто
int stickThemeMode = 1;
bool isDayTheme = false;
bool isSoundEnabled = true;
bool isHooliganMode = true;

// Ориентация экрана: 0 = Вертикальный (BtnA снизу), 1 = Правша (BtnA справа), 2 = Левша (BtnA слева)
int stickOrientationMode = 0;

// Сервисное меню: 0 = Главный, 1 = Память БТ, 2 = Звук, 3 = Хулиган, 4 = Тема, 5 = Ориентация, 6 = Версия
int serviceMenuPage = 0;

// Синхронизируемые часы (ЧЧ:ММ)
bool isTimeSynced = false;
int clockHour = 0;
int clockMinute = 0;
unsigned long lastMinuteTickMs = 0;

// Заряд батареи и мигание
int batteryLevel = 100;
bool isCharging = false;
unsigned long lastBatteryCheck = 0;
unsigned long lastBlinkTime = 0;
bool blinkState = true;

// Мигание скорости при превышении >= 60 км/ч
unsigned long lastSpeedBlinkTime = 0;
bool speedBlinkState = true;

// Удержание Центральной кнопки (BtnA) для выключения (отсчёт 5..1)
unsigned long btnAPressStart = 0;
bool btnAPowerOffTriggered = false;
int countdownSec = -1;

// Удержание 3 сек Правой кнопки (BtnB) в сервисном меню
unsigned long btnBPressStart = 0;
bool btnBLongActionTriggered = false;

NimBLEServer* pServer = nullptr;
NimBLECharacteristic* pChar = nullptr;
NimBLECharacteristic* pStatusChar = nullptr;

bool isLandscapeOrientation() {
  return (stickOrientationMode == 1 || stickOrientationMode == 2);
}

void applyOrientationState(int mode) {
  stickOrientationMode = constrain(mode, 0, 2);
  if (stickOrientationMode == 0) {
    M5.Display.setRotation(0); // Вертикальный (кнопка снизу)
  } else if (stickOrientationMode == 1) {
    M5.Display.setRotation(1); // Горизонтальный, кнопка справа (Правша)
  } else {
    M5.Display.setRotation(3); // Горизонтальный, кнопка слева (Левша)
  }
}

void applyThemeState(bool day) {
  isDayTheme = day;
  M5.Display.setBrightness(isDayTheme ? 255 : 180);
}

void playToneIfEnabled(int freq, int duration) {
  if (isSoundEnabled) {
    M5.Speaker.tone(freq, duration);
  }
}

void sendStatusToPhone() {
  if (pStatusChar == nullptr) return;

  String devicesInfo = "Нет";
  int bondCount = NimBLEDevice::getNumBonds();
  bool hasActivePeer = (pServer != nullptr && pServer->getConnectedCount() > 0);

  if (hasActivePeer) {
    std::vector<uint16_t> peers = pServer->getPeerDevices();
    if (!peers.empty()) {
      NimBLEConnInfo info = pServer->getPeerInfoByHandle(peers.front());
      String addr = String(info.getAddress().toString().c_str());
      addr.toUpperCase();
      devicesInfo = "Phone (" + addr + ")";
    }
  } else if (bondCount > 0) {
    NimBLEAddress addr = NimBLEDevice::getBondedAddress(0);
    String addrStr = String(addr.toString().c_str());
    addrStr.toUpperCase();
    devicesInfo = addrStr;
  }

  String statusPayload = "STATUS|" +
                         String(isSoundEnabled ? "1" : "0") + "|" +
                         String(isHooliganMode ? "1" : "0") + "|" +
                         String(FW_VERSION) + "|" +
                         devicesInfo + "|" +
                         String(stickThemeMode) + "|" +
                         String(stickOrientationMode);

  pStatusChar->setValue(statusPayload.c_str());
  if (isBleConnected) {
    pStatusChar->notify();
  }
}

int utf8Length(const String& s) {
  int count = 0;
  for (unsigned int i = 0; i < s.length(); i++) {
    if ((s[i] & 0xC0) != 0x80) count++;
  }
  return count;
}

String utf8Substring(const String& s, int startChar, int maxChars) {
  int curChar = 0;
  int startByte = -1;
  int endByte = s.length();

  for (unsigned int i = 0; i < s.length(); i++) {
    if ((s[i] & 0xC0) != 0x80) {
      if (curChar == startChar) startByte = i;
      if (curChar == startChar + maxChars) {
        endByte = i;
        break;
      }
      curChar++;
    }
  }
  if (startByte == -1) return "";
  return s.substring(startByte, endByte);
}

int readAccurateBatteryLevel() {
  int lvl = M5.Power.getBatteryLevel();
  if (lvl <= 0) {
    int mv = M5.Power.getBatteryVoltage();
    if (mv > 2500) {
      lvl = map(mv, 3300, 4180, 0, 100);
    }
  }
  return constrain(lvl, 0, 100);
}

void drawLightningBolt(int x, int y, uint16_t color) {
  M5.Display.fillTriangle(x + 4, y, x, y + 6, x + 4, y + 6, color);
  M5.Display.fillTriangle(x + 3, y + 5, x + 7, y + 5, x + 3, y + 11, color);
}

void drawBatteryIcon(int level, bool charging) {
  int x = 5;
  int y = isLandscapeOrientation() ? 7 : 10;
  int w = 20;
  int h = 11;

  if (!charging && level <= 5 && !blinkState) {
    return;
  }

  uint16_t borderColor = isDayTheme ? TFT_DARKGREY : TFT_LIGHTGREY;
  uint16_t fillColor;

  if (charging) {
    fillColor = isDayTheme ? TFT_BLUE : TFT_CYAN;
  } else if (level >= 90) {
    fillColor = isDayTheme ? 0x05E0 : TFT_GREEN;
  } else if (level >= 50) {
    fillColor = isDayTheme ? 0x8CE0 : 0xAFE0;
  } else if (level >= 15) {
    fillColor = isDayTheme ? 0xFD20 : TFT_YELLOW;
  } else {
    fillColor = TFT_RED;
  }

  M5.Display.drawRect(x, y, w, h, borderColor);
  M5.Display.fillRect(x + w, y + 3, 2, 5, borderColor);

  int displayPercent = (level >= 90) ? 100 : level;
  int fillWidth = ((w - 4) * displayPercent) / 100;
  if (fillWidth == 0 && level > 0) {
    fillWidth = 1;
  }
  if (fillWidth > 0) {
    M5.Display.fillRect(x + 2, y + 2, fillWidth, h - 4, fillColor);
  }

  if (charging) {
    drawLightningBolt(x + w + 4, y, isDayTheme ? 0xFD20 : TFT_YELLOW);
  } else {
    M5.Display.setTextDatum(middle_left);
    M5.Display.setFont(&fonts::Font0);
    M5.Display.setTextColor(level < 15 ? TFT_RED : borderColor);
    M5.Display.drawString(String(level) + "%", x + w + 4, y + (h / 2));
  }
}

void drawClockText() {
  uint16_t clockColor = isDayTheme ? TFT_BLACK : TFT_WHITE;
  String timeStr = "--:--";
  if (isTimeSynced) {
    String hStr = (clockHour < 10 ? "0" : "") + String(clockHour);
    String mStr = (clockMinute < 10 ? "0" : "") + String(clockMinute);
    timeStr = hStr + ":" + mStr;
  }
  int cx = isLandscapeOrientation() ? 120 : 78;
  int cy = isLandscapeOrientation() ? 12 : 15;
  M5.Display.setTextDatum(middle_center);
  M5.Display.setFont(&fonts::Font2);
  M5.Display.setTextColor(clockColor);
  M5.Display.drawString(timeStr, cx, cy);
}

void drawBluetoothIcon(bool connected) {
  int x = isLandscapeOrientation() ? 226 : 122;
  int y = isLandscapeOrientation() ? 13 : 16;
  uint16_t color = connected ? (isDayTheme ? TFT_BLUE : 0x04FF) : (isDayTheme ? TFT_LIGHTGREY : TFT_DARKGREY);

  M5.Display.drawFastVLine(x, y - 9, 19, color);
  M5.Display.drawFastVLine(x + 1, y - 9, 19, color);

  M5.Display.drawLine(x, y - 9, x + 6, y - 4, color);
  M5.Display.drawLine(x + 6, y - 4, x - 5, y + 5, color);

  M5.Display.drawLine(x, y + 9, x + 6, y + 4, color);
  M5.Display.drawLine(x + 6, y + 4, x - 5, y - 5, color);
}

uint16_t getTrafficArrowColor() {
  if (trafficStatus == "FREE") {
    return isDayTheme ? 0x03E0 : TFT_GREEN;
  } else if (trafficStatus == "MEDIUM") {
    return isDayTheme ? 0xE300 : TFT_YELLOW;
  } else if (trafficStatus == "JAM") {
    return TFT_RED;
  } else if (trafficStatus == "HARD") {
    return isDayTheme ? 0x8000 : 0x9800;
  }
  return isDayTheme ? TFT_BLUE : 0x04FF;
}

void drawArrowHead(int tipX, int tipY, float angleDeg, int size, uint16_t color) {
  float rad = (angleDeg - 90.0f) * PI / 180.0f;
  float perp = rad + PI / 2.0f;

  int baseX = tipX - cos(rad) * size;
  int baseY = tipY - sin(rad) * size;

  int x1 = baseX + cos(perp) * (size * 0.65f);
  int y1 = baseY + sin(perp) * (size * 0.65f);
  int x2 = baseX - cos(perp) * (size * 0.65f);
  int y2 = baseY - sin(perp) * (size * 0.65f);

  M5.Display.fillTriangle(tipX, tipY, x1, y1, x2, y2, color);
}
void drawManeuverIconAt(String dir, int cx, int cy) {
  float r = 3.8f;

  uint16_t arrowCol = getTrafficArrowColor();
  uint16_t dimColor = isDayTheme ? 0xBDF7 : 0x4208;
  uint16_t bgColor  = isDayTheme ? TFT_WHITE : TFT_BLACK;
  uint16_t waterCol = isDayTheme ? TFT_BLUE : TFT_CYAN;

  if (dir == "S" || dir == "UNK") {
    M5.Display.drawWideLine(cx, cy + 19, cx, cy - 9, r, arrowCol);
    drawArrowHead(cx, cy - 22, 0, 18, arrowCol);
  }
  else if (dir == "SL") {
    M5.Display.drawWideLine(cx + 6, cy + 19, cx + 6, cy + 3, r, arrowCol);
    M5.Display.drawWideLine(cx + 6, cy + 3, cx - 8, cy - 11, r, arrowCol);
    drawArrowHead(cx - 18, cy - 21, 315, 18, arrowCol);
  }
  else if (dir == "SR") {
    M5.Display.drawWideLine(cx - 6, cy + 19, cx - 6, cy + 3, r, arrowCol);
    M5.Display.drawWideLine(cx - 6, cy + 3, cx + 8, cy - 11, r, arrowCol);
    drawArrowHead(cx + 18, cy - 21, 45, 18, arrowCol);
  }
  else if (dir == "L") {
    M5.Display.drawWideLine(cx + 8, cy + 19, cx + 8, cy - 3, r, arrowCol);
    M5.Display.drawWideLine(cx + 8, cy - 3, cx - 11, cy - 3, r, arrowCol);
    drawArrowHead(cx - 26, cy - 3, 270, 18, arrowCol);
  }
  else if (dir == "R") {
    M5.Display.drawWideLine(cx - 8, cy + 19, cx - 8, cy - 3, r, arrowCol);
    M5.Display.drawWideLine(cx - 8, cy - 3, cx + 11, cy - 3, r, arrowCol);
    drawArrowHead(cx + 26, cy - 3, 90, 18, arrowCol);
  }
  else if (dir == "HL") {
    M5.Display.drawWideLine(cx + 10, cy + 19, cx + 10, cy - 9, r, arrowCol);
    M5.Display.drawWideLine(cx + 10, cy - 9, cx - 10, cy + 6, r, arrowCol);
    drawArrowHead(cx - 20, cy + 15, 225, 18, arrowCol);
  }
  else if (dir == "HR") {
    M5.Display.drawWideLine(cx - 10, cy + 19, cx - 10, cy - 9, r, arrowCol);
    M5.Display.drawWideLine(cx - 10, cy - 9, cx + 10, cy + 6, r, arrowCol);
    drawArrowHead(cx + 20, cy + 15, 135, 18, arrowCol);
  }
  else if (dir == "FL") {
    M5.Display.drawWideLine(cx, cy + 3, cx + 14, cy - 12, r * 0.8f, dimColor);
    drawArrowHead(cx + 21, cy - 19, 40, 14, dimColor);
    M5.Display.drawWideLine(cx, cy + 19, cx, cy + 3, r, arrowCol);
    M5.Display.drawWideLine(cx, cy + 3, cx - 13, cy - 11, r, arrowCol);
    drawArrowHead(cx - 22, cy - 20, 320, 17, arrowCol);
  }
  else if (dir == "FR") {
    M5.Display.drawWideLine(cx, cy + 3, cx - 14, cy - 12, r * 0.8f, dimColor);
    drawArrowHead(cx - 21, cy - 19, 320, 14, dimColor);
    M5.Display.drawWideLine(cx, cy + 19, cx, cy + 3, r, arrowCol);
    M5.Display.drawWideLine(cx, cy + 3, cx + 13, cy - 11, r, arrowCol);
    drawArrowHead(cx + 22, cy - 20, 40, 17, arrowCol);
  }
  else if (dir == "UL") {
    M5.Display.drawWideLine(cx + 10, cy + 19, cx + 10, cy - 6, r, arrowCol);
    M5.Display.fillArc(cx, cy - 6, 13, 7, 180, 360, arrowCol);
    M5.Display.drawWideLine(cx - 10, cy - 6, cx - 10, cy + 6, r, arrowCol);
    drawArrowHead(cx - 10, cy + 19, 180, 16, arrowCol);
  }
  else if (dir == "UR") {
    M5.Display.drawWideLine(cx - 10, cy + 19, cx - 10, cy - 6, r, arrowCol);
    M5.Display.fillArc(cx, cy - 6, 13, 7, 180, 360, arrowCol);
    M5.Display.drawWideLine(cx + 10, cy - 6, cx + 10, cy + 6, r, arrowCol);
    drawArrowHead(cx + 10, cy + 19, 180, 16, arrowCol);
  }
  else if (dir == "RND_IN") {
    M5.Display.fillArc(cx, cy - 4, 15, 8, 0, 360, arrowCol);
    M5.Display.drawWideLine(cx, cy + 21, cx, cy + 9, r, arrowCol);
    drawArrowHead(cx + 11, cy - 4, 0, 13, arrowCol);
  }
  else if (dir == "RND_OUT") {
    M5.Display.fillArc(cx - 5, cy + 2, 15, 8, 0, 360, dimColor);
    M5.Display.fillArc(cx - 5, cy + 2, 15, 8, 250, 360, arrowCol);
    M5.Display.drawWideLine(cx + 5, cy - 8, cx + 15, cy - 18, r, arrowCol);
    drawArrowHead(cx + 23, cy - 26, 45, 16, arrowCol);
  }
  else if (dir == "FERRY_IN") {
    M5.Display.drawWideLine(cx - 20, cy + 16, cx + 20, cy + 16, 1.8f, waterCol);
    M5.Display.drawWideLine(cx - 14, cy + 21, cx + 14, cy + 21, 1.8f, waterCol);
    M5.Display.fillRect(cx - 16, cy + 7, 32, 5, dimColor);
    M5.Display.drawWideLine(cx, cy - 20, cx, cy - 4, r, arrowCol);
    drawArrowHead(cx, cy + 6, 180, 15, arrowCol);
  }
  else if (dir == "FERRY_OUT") {
    M5.Display.drawWideLine(cx - 20, cy + 16, cx + 20, cy + 16, 1.8f, waterCol);
    M5.Display.fillRect(cx - 16, cy + 9, 32, 4, dimColor);
    M5.Display.drawWideLine(cx, cy + 6, cx, cy - 9, r, arrowCol);
    drawArrowHead(cx, cy - 22, 0, 15, arrowCol);
  }
  else if (dir == "EX_L") {
    M5.Display.drawWideLine(cx + 8, cy + 19, cx + 8, cy - 19, r * 0.85f, dimColor);
    M5.Display.drawWideLine(cx + 8, cy + 8, cx - 10, cy - 10, r, arrowCol);
    drawArrowHead(cx - 19, cy - 19, 315, 16, arrowCol);
  }
  else if (dir == "EX_R") {
    M5.Display.drawWideLine(cx - 8, cy + 19, cx - 8, cy - 19, r * 0.85f, dimColor);
    M5.Display.drawWideLine(cx - 8, cy + 8, cx + 10, cy - 10, r, arrowCol);
    drawArrowHead(cx + 19, cy - 19, 45, 16, arrowCol);
  }
  else if (dir == "WP") {
    M5.Display.drawWideLine(cx - 10, cy - 19, cx - 10, cy + 19, 2.5f, arrowCol);
    M5.Display.fillTriangle(cx - 8, cy - 19, cx + 18, cy - 9, cx - 8, cy + 1, isDayTheme ? 0xE300 : TFT_YELLOW);
  }
  else if (dir == "F") {
    M5.Display.fillSmoothCircle(cx, cy, 17, TFT_RED);
    M5.Display.fillSmoothCircle(cx, cy, 10, bgColor);
    M5.Display.fillSmoothCircle(cx, cy, 5, TFT_RED);
  }
}

void drawSingleLaneArrow(int x, int y, int angle, uint16_t color) {
  if (angle == 0) {
    M5.Display.drawFastVLine(x, y - 5, 12, color);
    M5.Display.drawFastVLine(x + 1, y - 5, 12, color);
    M5.Display.fillTriangle(x, y - 8, x - 4, y - 3, x + 5, y - 3, color);
  } else if (angle == 270) {
    M5.Display.drawFastVLine(x + 2, y - 2, 9, color);
    M5.Display.drawFastHLine(x - 4, y - 2, 7, color);
    M5.Display.fillTriangle(x - 7, y - 2, x - 2, y - 6, x - 2, y + 2, color);
  } else if (angle == 90) {
    M5.Display.drawFastVLine(x - 2, y - 2, 9, color);
    M5.Display.drawFastHLine(x - 2, y - 2, 7, color);
    M5.Display.fillTriangle(x + 7, y - 2, x + 2, y - 6, x + 2, y + 2, color);
  } else if (angle == 315) {
    M5.Display.drawLine(x + 2, y + 6, x + 2, y, color);
    M5.Display.drawLine(x + 2, y, x - 3, y - 5, color);
    M5.Display.fillTriangle(x - 6, y - 7, x - 5, y - 1, x, y - 6, color);
  } else if (angle == 45) {
    M5.Display.drawLine(x - 2, y + 6, x - 2, y, color);
    M5.Display.drawLine(x - 2, y, x + 3, y - 5, color);
    M5.Display.fillTriangle(x + 6, y - 7, x + 5, y - 1, x, y - 6, color);
  }
}

void drawLaneGuidanceBarAt(String dir, int cx, int ly) {
  uint16_t activeCol = isDayTheme ? TFT_BLACK : TFT_WHITE;
  uint16_t dimCol    = isDayTheme ? 0xBDF7    : 0x39E7;
  uint16_t markCol   = isDayTheme ? 0xCE79    : 0x2945;

  for (int dy = -6; dy <= 6; dy += 4) {
    M5.Display.drawFastVLine(cx - 13, ly + dy, 2, markCol);
    M5.Display.drawFastVLine(cx + 13, ly + dy, 2, markCol);
  }

  int ang1 = 270, ang2 = 0, ang3 = 90;
  bool act1 = false, act2 = false, act3 = false;

  if (dir == "L" || dir == "HL" || dir == "UL" || dir == "EX_L") {
    ang1 = 270; ang2 = 0; ang3 = 0;
    act1 = true;
  } else if (dir == "SL" || dir == "FL") {
    ang1 = 315; ang2 = 0; ang3 = 0;
    act1 = true; act2 = true;
  } else if (dir == "R" || dir == "HR" || dir == "UR" || dir == "EX_R") {
    ang1 = 0; ang2 = 0; ang3 = 90;
    act3 = true;
  } else if (dir == "SR" || dir == "FR") {
    ang1 = 0; ang2 = 0; ang3 = 45;
    act2 = true; act3 = true;
  } else if (dir == "RND_IN") {
    ang1 = 0; ang2 = 0; ang3 = 45;
    act2 = true; act3 = true;
  } else if (dir == "RND_OUT") {
    ang1 = 0; ang2 = 0; ang3 = 90;
    act3 = true;
  } else if (dir == "FERRY_IN" || dir == "FERRY_OUT" || dir == "WP" || dir == "F") {
    ang1 = 0; ang2 = 0; ang3 = 90;
    act3 = true;
  } else {
    ang1 = 0; ang2 = 0; ang3 = 0;
    act1 = true; act2 = true; act3 = true;
  }

  drawSingleLaneArrow(cx - 26, ly, ang1, act1 ? activeCol : dimCol);
  drawSingleLaneArrow(cx,      ly, ang2, act2 ? activeCol : dimCol);
  drawSingleLaneArrow(cx + 26, ly, ang3, act3 ? activeCol : dimCol);
}

uint16_t getSpeedTextColor(int speed, int limit, bool& needBlackOutline) {
  int over = speed - limit;
  needBlackOutline = false;
  if (!isHooliganMode || over <= 0) {
    return isDayTheme ? TFT_BLACK : TFT_WHITE;
  } else if (over <= 20) {
    if (isDayTheme) needBlackOutline = true;
    return TFT_YELLOW;
  } else {
    if (isDayTheme) needBlackOutline = true;
    return TFT_RED;
  }
}

void drawCenteredSpeedBlock(int speed, int limit, uint16_t unitColor) {
  int over = speed - limit;
  bool isCriticalOver = isHooliganMode && (over >= 60);

  String speedStr = String(speed);
  int digits = speedStr.length();
  int digitWidth = digits * 26;
  int gap = 8;
  int unitWidth = 30;
  int totalWidth = digitWidth + gap + unitWidth;

  int blockLeftX = 67 - (totalWidth / 2);
  int speedCenterX = blockLeftX + (digitWidth / 2);
  int unitCenterX  = blockLeftX + digitWidth + gap + (unitWidth / 2);

  int speedCenterY = 158;
  int unitCenterY  = 155;

  if (!(isCriticalOver && !speedBlinkState)) {
    bool needBlackOutline = false;
    uint16_t speedColor = getSpeedTextColor(speed, limit, needBlackOutline);

    M5.Display.setTextDatum(middle_center);
    M5.Display.setFont(&fonts::FreeSansBold24pt7b);

    if (needBlackOutline) {
      M5.Display.setTextColor(TFT_BLACK);
      M5.Display.drawString(speedStr, speedCenterX - 1, speedCenterY);
      M5.Display.drawString(speedStr, speedCenterX + 1, speedCenterY);
      M5.Display.drawString(speedStr, speedCenterX, speedCenterY - 1);
      M5.Display.drawString(speedStr, speedCenterX, speedCenterY + 1);
    }

    M5.Display.setTextColor(speedColor);
    M5.Display.drawString(speedStr, speedCenterX, speedCenterY);
  }

  M5.Display.setTextDatum(middle_center);
  M5.Display.setFont(&fonts::lgfxJapanGothic_16);
  M5.Display.setTextColor(unitColor);
  M5.Display.drawString("км", unitCenterX - 5, unitCenterY - 10);
  M5.Display.drawLine(unitCenterX + 6, unitCenterY - 3, unitCenterX - 4, unitCenterY + 9, unitColor);
M5.Display.drawLine(unitCenterX + 7, unitCenterY - 3, unitCenterX - 3, unitCenterY + 9, unitColor);
M5.Display.drawString("ч", unitCenterX + 9, unitCenterY + 10);
}
// Боковой блок скорости: всегда по центру правой зоны (X = 196, ширина под 3 цифры), км/ч строго снизу
void drawLandscapeSpeedBlock(int speed, int limit, uint16_t unitColor) {
int over = speed - limit;
bool isCriticalOver = isHooliganMode && (over >= 60);
// Правый блок от X=152 до X=240 (ширина 88 px -> вмещает 3 цифры FreeSansBold24pt7b), центр X=196
int zoneCenterX = 196;
int speedCenterY = 58;
int unitCenterY  = 93;
if (!(isCriticalOver && !speedBlinkState)) {
String speedStr = String(speed);
bool needBlackOutline = false;
uint16_t speedColor = getSpeedTextColor(speed, limit, needBlackOutline);
M5.Display.setTextDatum(middle_center);
M5.Display.setFont(&fonts::FreeSansBold24pt7b);
if (needBlackOutline) {
M5.Display.setTextColor(TFT_BLACK);
M5.Display.drawString(speedStr, zoneCenterX - 1, speedCenterY);
M5.Display.drawString(speedStr, zoneCenterX + 1, speedCenterY);
M5.Display.drawString(speedStr, zoneCenterX, speedCenterY - 1);
M5.Display.drawString(speedStr, zoneCenterX, speedCenterY + 1);
}
M5.Display.setTextColor(speedColor);
M5.Display.drawString(speedStr, zoneCenterX, speedCenterY);
}
M5.Display.setTextDatum(middle_center);
M5.Display.setFont(&fonts::lgfxJapanGothic_16);
M5.Display.setTextColor(unitColor);
M5.Display.drawString("км/ч", zoneCenterX, unitCenterY);
}
void drawStreetTwoLines(const String& street, uint16_t color) {
const int MAX_LINE_CHARS = 8;
M5.Display.setTextDatum(middle_center);
M5.Display.setFont(&fonts::lgfxJapanGothic_16);
M5.Display.setTextColor(color);
int totalChars = utf8Length(street);
if (totalChars <= MAX_LINE_CHARS) {
M5.Display.drawString(street, 67, 210);
return;
}
int splitCharIdx = -1;
for (int i = MAX_LINE_CHARS; i >= 1; i--) {
if (utf8Substring(street, i, 1) == " ") {
splitCharIdx = i;
break;
}
}
String line1, line2;
if (splitCharIdx > 0) {
line1 = utf8Substring(street, 0, splitCharIdx);
line2 = utf8Substring(street, splitCharIdx + 1, MAX_LINE_CHARS);
} else {
line1 = utf8Substring(street, 0, MAX_LINE_CHARS);
line2 = utf8Substring(street, MAX_LINE_CHARS, MAX_LINE_CHARS);
}
M5.Display.drawString(line1, 67, 199);
if (line2.length() > 0) {
M5.Display.drawString(line2, 67, 221);
}
}
void drawPowerOffScreen(int secLeft) {
uint16_t bgColor   = isDayTheme ? TFT_WHITE : TFT_BLACK;
uint16_t textColor = isDayTheme ? TFT_BLACK : TFT_WHITE;
int w = M5.Display.width();
int h = M5.Display.height();
M5.Display.startWrite();
M5.Display.fillScreen(bgColor);
M5.Display.drawRect(0, 0, w, h, TFT_RED);
M5.Display.drawRect(1, 1, w - 2, h - 2, TFT_RED);
M5.Display.setTextDatum(middle_center);
M5.Display.setFont(&fonts::lgfxJapanGothic_12);
M5.Display.setTextSize(1.0f, 1.0f);
M5.Display.setTextColor(TFT_RED);
M5.Display.drawString("Выключение", w / 2, isLandscapeOrientation() ? 32 : 65);
M5.Display.setFont(&fonts::FreeSansBold24pt7b);
M5.Display.setTextSize(isLandscapeOrientation() ? 1.5f : 2.0f, isLandscapeOrientation() ? 1.5f : 2.0f);
M5.Display.setTextColor(textColor);
M5.Display.drawString(String(secLeft), w / 2, isLandscapeOrientation() ? 86 : 145);
M5.Display.setTextSize(1.0f, 1.0f);
M5.Display.endWrite();
}
void drawBellIcon(int cx, int cy, bool enabled) {
uint16_t bellColor = enabled ? (isDayTheme ? 0x03E0 : TFT_GREEN) : (isDayTheme ? TFT_DARKGREY : TFT_LIGHTGREY);
uint16_t bgColor   = isDayTheme ? TFT_WHITE : TFT_BLACK;
M5.Display.drawCircle(cx, cy - 20, 4, bellColor);
M5.Display.fillCircle(cx, cy - 5, 14, bellColor);
M5.Display.fillRect(cx - 14, cy - 5, 29, 15, bellColor);
M5.Display.fillTriangle(cx - 14, cy + 2, cx - 20, cy + 13, cx - 14, cy + 13, bellColor);
M5.Display.fillTriangle(cx + 14, cy + 2, cx + 20, cy + 13, cx + 14, cy + 13, bellColor);
M5.Display.fillRect(cx - 20, cy + 9, 41, 5, bellColor);
M5.Display.fillCircle(cx, cy + 18, 5, bellColor);
if (!enabled) {
M5.Display.drawWideLine(cx - 23, cy - 20, cx + 23, cy + 20, 3.5f, bgColor);
M5.Display.drawWideLine(cx - 22, cy - 19, cx + 22, cy + 19, 2.2f, TFT_RED);
}
}
void drawCameraIcon(int cx, int cy, bool enabled) {
uint16_t camColor = enabled ? (isDayTheme ? 0x03E0 : TFT_GREEN) : (isDayTheme ? TFT_DARKGREY : TFT_LIGHTGREY);
uint16_t bgColor  = isDayTheme ? TFT_WHITE : TFT_BLACK;
M5.Display.fillRoundRect(cx - 11, cy - 21, 22, 8, 2, camColor);
M5.Display.fillTriangle(cx - 14, cy - 15, cx - 11, cy - 20, cx - 11, cy - 15, camColor);
M5.Display.fillTriangle(cx + 14, cy - 15, cx + 11, cy - 20, cx + 11, cy - 15, camColor);
M5.Display.fillRoundRect(cx - 24, cy - 15, 48, 32, 5, camColor);
M5.Display.fillCircle(cx - 16, cy - 8, 2, bgColor);
M5.Display.fillSmoothCircle(cx, cy + 2, 11, bgColor);
M5.Display.fillSmoothCircle(cx, cy + 2, 7, camColor);
if (!enabled) {
M5.Display.drawWideLine(cx - 26, cy - 22, cx + 26, cy + 20, 3.5f, bgColor);
M5.Display.drawWideLine(cx - 25, cy - 21, cx + 25, cy + 19, 2.2f, TFT_RED);
}
}
void drawThemeModeIcon(int cx, int cy, int mode) {
uint16_t sunColor  = isDayTheme ? 0xE300 : TFT_YELLOW;
uint16_t moonColor = isDayTheme ? TFT_BLUE : TFT_CYAN;
uint16_t bgColor   = isDayTheme ? TFT_WHITE : TFT_BLACK;
if (mode == 0 || mode == 2) {
for (int i = 0; i < 8; i++) {
float rad = i * 45.0f * PI / 180.0f;
int x1 = cx + cos(rad) * 16;
int y1 = cy + sin(rad) * 16;
int x2 = cx + cos(rad) * 23;
int y2 = cy + sin(rad) * 23;
M5.Display.drawWideLine(x1, y1, x2, y2, 2.2f, sunColor);
}
M5.Display.fillSmoothCircle(cx, cy, 12, sunColor);
if (mode == 2) {
M5.Display.setTextDatum(middle_center);
M5.Display.setFont(&fonts::FreeSansBold9pt7b);
M5.Display.setTextColor(TFT_BLACK);
M5.Display.drawString("A", cx, cy + 1);
}
} else {
M5.Display.fillSmoothCircle(cx - 2, cy, 16, moonColor);
M5.Display.fillSmoothCircle(cx + 6, cy - 5, 13, bgColor);
}
}
void drawStickOrientationIcon(int cx, int cy, int mode) {
uint16_t bodyColor   = isDayTheme ? TFT_NAVY  : TFT_CYAN;
uint16_t screenColor = isDayTheme ? 0xE71C    : 0x2104;
uint16_t btnColor    = isDayTheme ? 0xE300    : TFT_YELLOW;
if (mode == 0) {
M5.Display.drawRoundRect(cx - 12, cy - 22, 24, 44, 4, bodyColor);
M5.Display.drawRoundRect(cx - 11, cy - 21, 22, 42, 3, bodyColor);
M5.Display.fillRect(cx - 8, cy - 18, 16, 26, screenColor);
M5.Display.fillCircle(cx, cy + 14, 4, btnColor);
} else if (mode == 1) {
M5.Display.drawRoundRect(cx - 22, cy - 12, 44, 24, 4, bodyColor);
M5.Display.drawRoundRect(cx - 21, cy - 11, 42, 22, 3, bodyColor);
M5.Display.fillRect(cx - 18, cy - 8, 26, 16, screenColor);
M5.Display.fillCircle(cx + 14, cy, 4, btnColor);
} else {
M5.Display.drawRoundRect(cx - 22, cy - 12, 44, 24, 4, bodyColor);
M5.Display.drawRoundRect(cx - 21, cy - 11, 42, 22, 3, bodyColor);
M5.Display.fillRect(cx - 8, cy - 8, 26, 16, screenColor);
M5.Display.fillCircle(cx - 14, cy, 4, btnColor);
}
}
void drawServiceMenuScreen() {
  uint16_t bgColor     = isDayTheme ? TFT_WHITE     : TFT_BLACK;
  uint16_t headerColor = isDayTheme ? TFT_NAVY      : TFT_YELLOW;
  uint16_t subTitleCol = isDayTheme ? TFT_BLUE      : TFT_CYAN;
  uint16_t textColor   = isDayTheme ? TFT_BLACK     : TFT_WHITE;
  uint16_t subColor    = isDayTheme ? TFT_DARKGREY  : TFT_LIGHTGREY;
  uint16_t lineColor   = isDayTheme ? TFT_LIGHTGREY : TFT_DARKGREY;

  bool landscape = isLandscapeOrientation();
  int w = M5.Display.width();
  int cx = w / 2;

  M5.Display.startWrite();
  M5.Display.fillScreen(bgColor);

  drawBatteryIcon(batteryLevel, isCharging);
  drawClockText();
  drawBluetoothIcon(isBleConnected);

  M5.Display.setFont(&fonts::lgfxJapanGothic_12);
  M5.Display.setTextSize(1.0f, 1.0f);
  M5.Display.setTextColor(headerColor);

  if (landscape) {
    M5.Display.setTextDatum(middle_center);
    M5.Display.drawString("Сервисное меню", cx, 29);
    M5.Display.drawFastHLine(8, 38, w - 16, lineColor);
  } else {
    M5.Display.setTextDatum(middle_left);
    M5.Display.drawString("Сервисное", 10, 35);
    M5.Display.setTextDatum(middle_right);
    M5.Display.drawString("меню", 125, 49);
    M5.Display.drawFastHLine(10, 60, 115, lineColor);
  }

  int titleY = landscape ? 48 : 75;
  int iconY  = landscape ? 76 : 124;
  int stateY = landscape ? 103 : 163;
  int foot1Y = landscape ? 120 : 198;
  int foot2Y = landscape ? 120 : 218;

  M5.Display.setTextDatum(middle_center);

  if (serviceMenuPage == 1) {
    M5.Display.setFont(&fonts::lgfxJapanGothic_16);
    M5.Display.setTextColor(subTitleCol);
    M5.Display.drawString("Память БТ", cx, titleY);

    int bondCount = NimBLEDevice::getNumBonds();
    bool hasActivePeer = (pServer != nullptr && pServer->getConnectedCount() > 0);
    int yPos = landscape ? 66 : 96;

    if (bondCount == 0 && !hasActivePeer) {
      M5.Display.setFont(&fonts::lgfxJapanGothic_12);
      M5.Display.setTextColor(subColor);
      M5.Display.drawString("Нет устройств", cx, landscape ? 82 : 130);
    } else {
      if (hasActivePeer) {
        std::vector<uint16_t> peers = pServer->getPeerDevices();
        if (!peers.empty()) {
          NimBLEConnInfo info = pServer->getPeerInfoByHandle(peers.front());
          String activeAddr = String(info.getAddress().toString().c_str());
          activeAddr.toUpperCase();
          M5.Display.setFont(&fonts::lgfxJapanGothic_12);
          M5.Display.setTextColor(textColor);
          M5.Display.drawString("Phone (BLE)", cx, yPos);
          yPos += 14;
          M5.Display.setFont(&fonts::Font0);
          M5.Display.setTextColor(subColor);
          M5.Display.drawString(activeAddr, cx, yPos);
        }
      } else {
        NimBLEAddress addr = NimBLEDevice::getBondedAddress(0);
        String addrStr = String(addr.toString().c_str());
        addrStr.toUpperCase();
        M5.Display.setFont(&fonts::lgfxJapanGothic_12);
        M5.Display.setTextColor(textColor);
        M5.Display.drawString("Устр. #1", cx, yPos);
        yPos += 14;
        M5.Display.setFont(&fonts::Font0);
        M5.Display.setTextColor(subColor);
        M5.Display.drawString(addrStr, cx, yPos);
      }
    }

    M5.Display.drawFastHLine(8, landscape ? 109 : 182, w - 16, lineColor);
    M5.Display.setFont(&fonts::lgfxJapanGothic_12);
    M5.Display.setTextColor(subColor);
    if (landscape) {
      M5.Display.drawString("ПрК 3с Сброс | ЦК назад", cx, foot1Y);
    } else {
      M5.Display.drawString("ПрК 3с Сброс", cx, foot1Y);
      M5.Display.drawString("ЦК назад", cx, foot2Y);
    }
  }
  else if (serviceMenuPage == 2) {
    M5.Display.setFont(&fonts::lgfxJapanGothic_16);
    M5.Display.setTextColor(subTitleCol);
    M5.Display.drawString("Звук", cx, titleY);

    drawBellIcon(landscape ? 55 : cx, iconY, isSoundEnabled);

    M5.Display.setFont(&fonts::lgfxJapanGothic_12);
    M5.Display.setTextColor(isSoundEnabled ? (isDayTheme ? 0x03E0 : TFT_GREEN) : TFT_RED);
    M5.Display.drawString(isSoundEnabled ? "Включен" : "Выключен", landscape ? 150 : cx, landscape ? iconY : stateY);

    M5.Display.drawFastHLine(8, landscape ? 109 : 182, w - 16, lineColor);
    M5.Display.setFont(&fonts::lgfxJapanGothic_12);
    M5.Display.setTextColor(subColor);
    if (landscape) {
      M5.Display.drawString("ПрК 3с Звук | ЦК назад", cx, foot1Y);
    } else {
      M5.Display.drawString("ПрК 3с Звук", cx, foot1Y);
      M5.Display.drawString("ЦК назад", cx, foot2Y);
    }
  }
  else if (serviceMenuPage == 3) {
    M5.Display.setFont(&fonts::lgfxJapanGothic_16);
    M5.Display.setTextColor(subTitleCol);
    M5.Display.drawString("Хулиган", cx, titleY);

    drawCameraIcon(landscape ? 55 : cx, iconY, isHooliganMode);

    M5.Display.setFont(&fonts::lgfxJapanGothic_12);
    M5.Display.setTextColor(isHooliganMode ? (isDayTheme ? 0x03E0 : TFT_GREEN) : TFT_RED);
    M5.Display.drawString(isHooliganMode ? "Включен" : "Выключен", landscape ? 150 : cx, landscape ? iconY : stateY);

    M5.Display.drawFastHLine(8, landscape ? 109 : 182, w - 16, lineColor);
    M5.Display.setFont(&fonts::lgfxJapanGothic_12);
    M5.Display.setTextColor(subColor);
    if (landscape) {
      M5.Display.drawString("ПрК 3с Режим | ЦК назад", cx, foot1Y);
    } else {
      M5.Display.drawString("ПрК 3с Режим", cx, foot1Y);
      M5.Display.drawString("ЦК назад", cx, foot2Y);
    }
  }
  else if (serviceMenuPage == 4) {
    M5.Display.setFont(&fonts::lgfxJapanGothic_16);
    M5.Display.setTextColor(subTitleCol);
    M5.Display.drawString("Тема", cx, titleY);

    drawThemeModeIcon(landscape ? 55 : cx, iconY, stickThemeMode);

    M5.Display.setFont(&fonts::lgfxJapanGothic_12);
    String modeLabel = (stickThemeMode == 0) ? "Светлая" : ((stickThemeMode == 1) ? "Темная" : "Авто");
    uint16_t modeColor = (stickThemeMode == 2) ? (isDayTheme ? 0x03E0 : TFT_GREEN) : textColor;
    M5.Display.setTextColor(modeColor);
    M5.Display.drawString(modeLabel, landscape ? 150 : cx, landscape ? iconY : stateY);

    M5.Display.drawFastHLine(8, landscape ? 109 : 182, w - 16, lineColor);
    M5.Display.setFont(&fonts::lgfxJapanGothic_12);
    M5.Display.setTextColor(subColor);
    if (landscape) {
      M5.Display.drawString("ПрК 3с Изм. | ЦК назад", cx, foot1Y);
    } else {
      M5.Display.drawString("ПрК 3 сек Изм.", cx, foot1Y);
      M5.Display.drawString("ЦК назад", cx, foot2Y);
    }
  }
  else if (serviceMenuPage == 5) {
    M5.Display.setFont(&fonts::lgfxJapanGothic_16);
    M5.Display.setTextColor(subTitleCol);
    if (landscape) {
      M5.Display.drawString("Ориентация", cx, titleY);
    } else {
      M5.Display.drawString("Ориент-", cx, 71);
      M5.Display.drawString("ация", cx, 87);
    }

    drawStickOrientationIcon(landscape ? 55 : cx, landscape ? iconY : 126, stickOrientationMode);

    M5.Display.setFont(&fonts::lgfxJapanGothic_12);
    String orientLabel = (stickOrientationMode == 0) ? "Горизонт." : ((stickOrientationMode == 1) ? "Правша" : "Левша");
    M5.Display.setTextColor(textColor);
    M5.Display.drawString(orientLabel, landscape ? 155 : cx, landscape ? iconY : stateY);

    M5.Display.drawFastHLine(8, landscape ? 109 : 182, w - 16, lineColor);
    M5.Display.setFont(&fonts::lgfxJapanGothic_12);
    M5.Display.setTextColor(subColor);
    if (landscape) {
      M5.Display.drawString("ПрК 3с Изм. | ЦК назад", cx, foot1Y);
    } else {
      M5.Display.drawString("ПрК 3 сек Изм.", cx, foot1Y);
      M5.Display.drawString("ЦК назад", cx, foot2Y);
    }
  }
  else if (serviceMenuPage == 6) {
    M5.Display.setFont(&fonts::lgfxJapanGothic_16);
    M5.Display.setTextColor(subTitleCol);
    M5.Display.drawString("Версия", cx, titleY);

    M5.Display.setFont(&fonts::FreeSansBold18pt7b);
    M5.Display.setTextColor(textColor);
    M5.Display.drawString(FW_VERSION, cx, landscape ? 78 : 130);

    M5.Display.drawFastHLine(8, landscape ? 109 : 182, w - 16, lineColor);
    M5.Display.setFont(&fonts::lgfxJapanGothic_12);
    M5.Display.setTextColor(subColor);
    M5.Display.drawString("ЦК назад", cx, landscape ? foot1Y : 208);
  }

  M5.Display.endWrite();
}

void updateScreen() {
  if (countdownSec > 0) {
    drawPowerOffScreen(countdownSec);
    return;
  }

  if (serviceMenuPage > 0) {
    drawServiceMenuScreen();
    return;
  }

  uint16_t bgColor      = isDayTheme ? TFT_WHITE     : TFT_BLACK;
  uint16_t distColor    = isDayTheme ? TFT_NAVY      : TFT_YELLOW;
  uint16_t unitColor    = isDayTheme ? TFT_DARKGREY  : TFT_LIGHTGREY;
  uint16_t streetColor  = isDayTheme ? TFT_BLUE      : TFT_CYAN;
  uint16_t lineColor    = isDayTheme ? TFT_LIGHTGREY : TFT_DARKGREY;

  M5.Display.startWrite();
  M5.Display.fillScreen(bgColor);

  drawBatteryIcon(batteryLevel, isCharging);
  drawClockText();
  drawBluetoothIcon(isBleConnected);

  if (isLandscapeOrientation()) {
    // === БОКОВОЙ РЕЖИМ (240x135) ===
    M5.Display.drawFastHLine(4, 24, 232, lineColor);

    // Левая половина (X: 0..151): стрелка слева (X=30), полосы и дистанция по центру X=98
    drawManeuverIconAt(dirCode, 30, 63);
    drawLaneGuidanceBarAt(dirCode, 98, 44);

    M5.Display.setTextDatum(middle_center);
    M5.Display.setTextColor(distColor);
    M5.Display.setFont(&fonts::lgfxJapanGothic_24);
    M5.Display.drawString(distText, 98, 80);

    // Вертикальный разделитель с запасом места под "2.5 км"
    M5.Display.drawFastVLine(152, 28, 76, lineColor);

    // Правая половина (X: 153..240): скорость строго по центру X=196, км/ч снизу
    drawLandscapeSpeedBlock(currentSpeed, speedLimit, unitColor);

    // Нижний блок: разделитель и улица во всю ширину
    M5.Display.drawFastHLine(4, 108, 232, lineColor);
    M5.Display.setTextDatum(middle_center);
    M5.Display.setFont(&fonts::lgfxJapanGothic_16);
    M5.Display.setTextColor(streetColor);
    M5.Display.drawString(utf8Substring(streetText, 0, 17), 120, 122);

    if (isHooliganMode && (currentSpeed - speedLimit) >= 60) {
      M5.Display.drawRect(0, 0, 240, 135, TFT_RED);
      M5.Display.drawRect(1, 1, 238, 133, TFT_RED);
    }
  } else {
    // === ВЕРТИКАЛЬНЫЙ РЕЖИМ (135x240) ===
    drawManeuverIconAt(dirCode, 67, 44);
drawLaneGuidanceBarAt(dirCode, 67, 81);
M5.Display.setTextDatum(middle_center);
M5.Display.setTextColor(distColor);
M5.Display.setFont(&fonts::lgfxJapanGothic_24);
M5.Display.drawString(distText, 67, 109);
M5.Display.drawFastHLine(10, 130, 115, lineColor);
drawCenteredSpeedBlock(currentSpeed, speedLimit, unitColor);
M5.Display.drawFastHLine(10, 180, 115, lineColor);
drawStreetTwoLines(streetText, streetColor);
if (isHooliganMode && (currentSpeed - speedLimit) >= 60) {
M5.Display.drawRect(0, 0, 135, 240, TFT_RED);
M5.Display.drawRect(1, 1, 133, 238, TFT_RED);
}
}
M5.Display.endWrite();
}
void resetBluetoothAndEnterPairing() {
if (pServer != nullptr) {
std::vector<uint16_t> peers = pServer->getPeerDevices();
for (uint16_t connHandle : peers) {
pServer->disconnect(connHandle);
}
}
NimBLEDevice::deleteAllBonds();
NimBLEDevice::setSecurityAuth(false, false, false);
NimBLEAdvertising* pAdvertising = NimBLEDevice::getAdvertising();
pAdvertising->stop();
delay(100);
pAdvertising->addServiceUUID(SERVICE_UUID);
pAdvertising->start();
dirCode = "S";
distText = "-- м";
currentSpeed = 0;
trafficStatus = "NONE";
streetText = "Сопряжение";
lastRawData = "";
if (pChar != nullptr) {
pChar->setValue("S|-- м|0|60|Сопряжение|KEEP|NONE");
}
playToneIfEnabled(1600, 120);
delay(160);
playToneIfEnabled(2200, 180);
isBleConnected = false;
needRedraw = true;
}
void parseBleData(String data) {
if (data.startsWith("CMD|")) {
if (data.startsWith("CMD|TIME|")) {
int p2 = data.indexOf('|', 9);
if (p2 > 9) {
int h = data.substring(9, p2).toInt();
int m = data.substring(p2 + 1).toInt();
if (h >= 0 && h < 24 && m >= 0 && m < 60) {
clockHour = h;
clockMinute = m;
isTimeSynced = true;
lastMinuteTickMs = millis();
needRedraw = true;
}
}
} else if (data == "CMD|SOUND|1") {
isSoundEnabled = true;
M5.Speaker.tone(2000, 100);
needRedraw = true;
needNotifyStatus = true;
} else if (data == "CMD|SOUND|0") {
isSoundEnabled = false;
needRedraw = true;
needNotifyStatus = true;
} else if (data == "CMD|HOOLIGAN|1") {
isHooliganMode = true;
playToneIfEnabled(2000, 100);
needRedraw = true;
needNotifyStatus = true;
} else if (data == "CMD|HOOLIGAN|0") {
isHooliganMode = false;
playToneIfEnabled(1500, 100);
needRedraw = true;
needNotifyStatus = true;
} else if (data.startsWith("CMD|THEME_MODE|")) {
int p3 = data.indexOf('|', 15);
int newMode = (p3 > 15) ? data.substring(15, p3).toInt() : data.substring(15).toInt();
if (newMode >= 0 && newMode <= 2) {
stickThemeMode = newMode;
if (stickThemeMode == 0) {
applyThemeState(true);
} else if (stickThemeMode == 1) {
applyThemeState(false);
} else if (p3 > 15) {
String autoFlag = data.substring(p3 + 1);
autoFlag.trim();
if (autoFlag == "L") applyThemeState(true);
else if (autoFlag == "D") applyThemeState(false);
}
playToneIfEnabled(1800, 70);
needRedraw = true;
needNotifyStatus = true;
}
} else if (data.startsWith("CMD|ORIENTATION|")) {
int newOrient = data.substring(16).toInt();
if (newOrient >= 0 && newOrient <= 2) {
applyOrientationState(newOrient);
playToneIfEnabled(1800, 70);
needRedraw = true;
needNotifyStatus = true;
}
} else if (data.startsWith("CMD|AUTO_THEME|")) {
String flag = data.substring(15);
flag.trim();
if (stickThemeMode == 2) {
if (flag == "L" && !isDayTheme) {
applyThemeState(true);
needRedraw = true;
} else if (flag == "D" && isDayTheme) {
applyThemeState(false);
needRedraw = true;
}
}
} else if (data == "CMD|RESET_BT") {
resetBluetoothAndEnterPairing();
} else if (data == "CMD|GET_STATUS") {
needNotifyStatus = true;
}
return;
}
int p1 = data.indexOf('|');
int p2 = data.indexOf('|', p1 + 1);
int p3 = data.indexOf('|', p2 + 1);
int p4 = data.indexOf('|', p3 + 1);
int p5 = data.indexOf('|', p4 + 1);
int p6 = data.indexOf('|', p5 + 1);
int p7 = data.indexOf('|', p6 + 1);
if (p1 > 0 && p2 > p1 && p3 > p2) {
String newDir = data.substring(0, p1);
String newDist = data.substring(p1 + 1, p2);
int newSpeed = data.substring(p2 + 1, p3).toInt();
if (newDir != dirCode) {
playBeep = true;
}
dirCode = newDir;
distText = newDist;
currentSpeed = newSpeed;
if (p4 > p3) {
int newLimit = data.substring(p3 + 1, p4).toInt();
if (newLimit > 0) speedLimit = newLimit;
if (p5 > p4) {
streetText = data.substring(p4 + 1, p5);
String themeFlag = (p6 > p5) ? data.substring(p5 + 1, p6) : data.substring(p5 + 1);
themeFlag.trim();
if (themeFlag == "L" && !isDayTheme) {
applyThemeState(true);
} else if (themeFlag == "D" && isDayTheme) {
applyThemeState(false);
}
if (p6 > p5) {
String newTraffic = (p7 > p6) ? data.substring(p6 + 1, p7) : data.substring(p6 + 1);
newTraffic.trim();
if (newTraffic.length() > 0) {
trafficStatus = newTraffic;
}
if (p7 > p6) {
String timePart = data.substring(p7 + 1);
timePart.trim();
int colonIdx = timePart.indexOf(':');
if (colonIdx > 0) {
int h = timePart.substring(0, colonIdx).toInt();
int m = timePart.substring(colonIdx + 1).toInt();
if (h >= 0 && h < 24 && m >= 0 && m < 60) {
clockHour = h;
clockMinute = m;
isTimeSynced = true;
lastMinuteTickMs = millis();
}
}
}
}
} else {
streetText = data.substring(p4 + 1);
}
} else {
streetText = data.substring(p3 + 1);
}
needRedraw = true;
}
}
void powerOffDevice() {
drawPowerOffScreen(0);
playToneIfEnabled(1200, 150);
delay(180);
playToneIfEnabled(700, 250);
delay(350);
M5.Power.powerOff();
}
void setup() {
auto cfg = M5.config();
M5.begin(cfg);
applyOrientationState(0);
applyThemeState(false);
M5.Speaker.setVolume(180);
M5.BtnB.setHoldThresh(800);
batteryLevel = readAccurateBatteryLevel();
isCharging = M5.Power.isCharging();
NimBLEDevice::init("StickS3-Navi");
NimBLEDevice::setSecurityAuth(false, false, false);
pServer = NimBLEDevice::createServer();
NimBLEService* pService = pServer->createService(SERVICE_UUID);
pChar = pService->createCharacteristic(
CHARACTERISTIC_UUID,
NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR
);
pChar->setValue("S|-- м|0|60|Ожидание|KEEP|NONE");
pStatusChar = pService->createCharacteristic(
STATUS_CHAR_UUID,
NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY
);
pService->start();
sendStatusToPhone();
NimBLEAdvertising* pAdvertising = NimBLEDevice::getAdvertising();
pAdvertising->addServiceUUID(SERVICE_UUID);
pAdvertising->start();
}
void loop() {
M5.update();
if (isTimeSynced && (millis() - lastMinuteTickMs >= 60000)) {
lastMinuteTickMs += 60000;
clockMinute++;
if (clockMinute >= 60) {
clockMinute = 0;
clockHour = (clockHour + 1) % 24;
}
needRedraw = true;
}
if (M5.BtnA.isPressed()) {
if (btnAPressStart == 0) {
btnAPressStart = millis();
btnAPowerOffTriggered = false;
} else {
unsigned long heldMs = millis() - btnAPressStart;
if (heldMs >= 6000 && !btnAPowerOffTriggered) {
btnAPowerOffTriggered = true;
powerOffDevice();
} else if (heldMs >= 1000 && !btnAPowerOffTriggered) {
int secLeft = 6 - (heldMs / 1000);
if (secLeft != countdownSec) {
countdownSec = secLeft;
needRedraw = true;
}
}
}
} else {
if (btnAPressStart > 0) {
unsigned long heldMs = millis() - btnAPressStart;
if (heldMs < 800 && !btnAPowerOffTriggered) {
if (serviceMenuPage > 0) {
serviceMenuPage = 0;
} else {
stickThemeMode = isDayTheme ? 1 : 0;
applyThemeState(stickThemeMode == 0);
needNotifyStatus = true;
}
playToneIfEnabled(1800, 40);
}
if (countdownSec != -1) {
countdownSec = -1;
}
needRedraw = true;
}
btnAPressStart = 0;
btnAPowerOffTriggered = false;
}
if (M5.BtnB.wasDoubleClicked()) {
if (serviceMenuPage == 0) {
serviceMenuPage = 1;
playToneIfEnabled(1500, 40);
needRedraw = true;
}
}
if (M5.BtnB.wasSingleClicked()) {
if (serviceMenuPage > 0) {
serviceMenuPage = (serviceMenuPage % 6) + 1;
playToneIfEnabled(1500, 40);
needRedraw = true;
}
}
if (M5.BtnB.isPressed()) {
if (btnBPressStart == 0) {
btnBPressStart = millis();
btnBLongActionTriggered = false;
} else if (!btnBLongActionTriggered && (millis() - btnBPressStart >= 3000)) {
btnBLongActionTriggered = true;
if (serviceMenuPage == 2) {
isSoundEnabled = !isSoundEnabled;
if (isSoundEnabled) {
M5.Speaker.tone(2000, 120);
}
needRedraw = true;
needNotifyStatus = true;
} else if (serviceMenuPage == 3) {
isHooliganMode = !isHooliganMode;
playToneIfEnabled(2000, 120);
needRedraw = true;
needNotifyStatus = true;
} else if (serviceMenuPage == 4) {
stickThemeMode = (stickThemeMode + 1) % 3;
if (stickThemeMode == 0) {
applyThemeState(true);
} else if (stickThemeMode == 1) {
applyThemeState(false);
}
playToneIfEnabled(2000, 120);
needRedraw = true;
needNotifyStatus = true;
} else if (serviceMenuPage == 5) {
applyOrientationState((stickOrientationMode + 1) % 3);
playToneIfEnabled(2000, 120);
needRedraw = true;
needNotifyStatus = true;
} else if (serviceMenuPage == 1 || serviceMenuPage == 0) {
resetBluetoothAndEnterPairing();
}
}
} else {
btnBPressStart = 0;
btnBLongActionTriggered = false;
}
if (millis() - lastBatteryCheck >= 3000) {
lastBatteryCheck = millis();
int newLevel = readAccurateBatteryLevel();
bool newCharging = M5.Power.isCharging();
if (newLevel != batteryLevel || newCharging != isCharging) {
batteryLevel = newLevel;
isCharging = newCharging;
needRedraw = true;
}
}
if (!isCharging && batteryLevel <= 5) {
if (millis() - lastBlinkTime >= 500) {
lastBlinkTime = millis();
blinkState = !blinkState;
needRedraw = true;
}
} else if (!blinkState) {
blinkState = true;
needRedraw = true;
}
if (isHooliganMode && (currentSpeed - speedLimit) >= 60 && countdownSec == -1 && serviceMenuPage == 0) {
if (millis() - lastSpeedBlinkTime >= 350) {
lastSpeedBlinkTime = millis();
speedBlinkState = !speedBlinkState;
needRedraw = true;
}
} else if (!speedBlinkState) {
speedBlinkState = true;
needRedraw = true;
}
if (pServer != nullptr) {
isBleConnected = (pServer->getConnectedCount() > 0);
if (isBleConnected != lastBleConnected) {
lastBleConnected = isBleConnected;
needRedraw = true;
if (isBleConnected) {
needNotifyStatus = true;
} else {
NimBLEDevice::getAdvertising()->start();
}
}
}
if (pChar != nullptr) {
std::string val = pChar->getValue();
String currentData = String(val.c_str());
if (currentData.length() > 0 && currentData != lastRawData) {
lastRawData = currentData;
parseBleData(currentData);
}
}
if (needNotifyStatus) {
sendStatusToPhone();
needNotifyStatus = false;
}
if (playBeep) {
playToneIfEnabled(2200, 120);
playBeep = false;
}
if (needRedraw) {
updateScreen();
needRedraw = false;
}
delay(40);
}