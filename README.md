# HyperPill

**ColorOS 17–style Lockscreen Notification Pill & Full-Bleed Immersive Media for HyperOS (Xposed / LSPosed Module)**

*Module Xposed / LSPosed mang thanh thông báo dạng viên thuốc & trình phát nhạc toàn màn hình phong cách ColorOS 17 lên màn hình khóa HyperOS.*

---

## English

### Features
- **ColorOS 17 Spring Physics Engine (`120Hz`):** Pure-Kotlin damped spring physics powering tactile press (`0.92×`), horizontal carousel with rubber-band overscroll, dynamic capsule width, and interruptible mid-flight reversals.
- **Interactive Pill ↔ Stack Morphing:** Bidirectional swipe scrubbing between the collapsed Pill and expanded Notification Stack, synchronized with HyperOS lockscreen clock handoff and seekbar-aware collapse gestures.
- **Full-Bleed Immersive Media Player:** Tap the Media Pill artwork to expand an edge-to-edge lockscreen player with AGSL Ambient Mesh backdrop, Play/Pause breathing artwork (`Full-Bleed ↔ 0.86× rounded card`), HyperOS 4 Liquid Glass control card, a One UI–style seek bar wave tinted by the album cover, iOS-style media controls, and smooth sleep collapse into AOD.
- **Panoramic AOD Morph:** Smooth overdamped scale (`1.0× ↔ 0.90×`), scrim, and stroke transitions between Lockscreen and Full AOD with zero idle animation loops.
- **Multi-Device Auto Placement:** Automatically detects optical low UDFPS, ultrasonic high UDFPS, or side-mounted fingerprint sensors at runtime via `MiuiGxzwUtils` with multi-tier fallback—always yielding touch inside the fingerprint exclusion zone and staying clear of lockscreen shortcuts and charging text.
- **Minimalist Monochrome UI & Hot-Reload:** Clean Light/Dark settings app with live preview, instant broadcast hot-reload (no reboot needed for config changes), and System / Vietnamese / English language support.

### Requirements
- Xiaomi / Redmi / POCO device running **HyperOS** (Android 14–16)
- Rooted with **LSPosed** installed

### Installation
1. Download the latest APK from [Releases](https://github.com/KreneNov/HyperPill/releases).
2. Install the APK and enable **HyperPill** in **LSPosed Manager**.
3. Ensure **`SystemUI` (`com.android.systemui`)** is checked in the module scope.
4. **Reboot your device** (recommended over repeatedly killing `SystemUI` to avoid triggering LSPosed Safe Mode).
5. Open the **HyperPill** app to customize height, width, lift, blur, AOD brightness, and effects with instant hot-reload.

### Build from Source
```bash
git clone https://github.com/KreneNov/HyperPill.git
cd HyperPill
./gradlew testDebugUnitTest assembleDebug
```

---

## Tiếng Việt

### Tính năng nổi bật
- **Lõi vật lý lò xo ColorOS 17 (`120Hz`):** Thuần Kotlin, hỗ trợ nhấn lún xúc giác (`0.92×`), vuốt ngang chuyển thẻ kèm hiệu ứng dây thun (rubber-band), tự co giãn bề rộng và đảo chiều mượt giữa không trung.
- **Biến hình Pill ↔ Stack bám tay:** Kéo 2 chiều tương tác giữa viên thuốc và chồng thông báo, đồng bộ mượt với đồng hồ màn khóa HyperOS và nhận diện thông minh vùng thanh tua nhạc.
- **Trình phát nhạc toàn màn hình (Immersive Media):** Chạm vào ảnh bìa trên Media Pill để bung trình phát tràn viền với nền cực quang AGSL, hiệu ứng bìa album co giãn theo Play/Pause (`Full-Bleed ↔ 0.86×`), thẻ điều khiển Liquid Glass đồng bộ HyperOS 4, thanh nhạc gợn sóng kiểu One UI theo màu ảnh bìa, nút nhạc tối giản kiểu iOS và thu gọn mượt khi tắt màn hình vào AOD.
- **Chuyển cảnh Full AOD ↔ Màn khóa:** Chuyển đổi tỷ lệ (`1.0× ↔ 0.90×`), lớp phủ tối và viền kính êm ái, dừng hẳn vòng lặp nền khi nghỉ trên AOD để tiết kiệm pin.
- **Tự động nhận diện đa thiết bị:** Đọc tọa độ cảm biến vân tay lúc chạy (vân quang học thấp, vân siêu âm cao, vân cạnh viền), tự động bố trí trên/dưới vân tay, luôn nhường chạm cho cảm biến và không đè dòng báo sạc.
- **Giao diện tối giản Trắng – Đen & Hot-Reload:** Ứng dụng cài đặt gọn gàng theo chuẩn LSPosed, hỗ trợ Live Preview, đồng bộ cấu hình tức thì không cần khởi động lại máy, hỗ trợ chọn **Ngôn ngữ hệ thống / Tiếng Việt / English**.

### Yêu cầu & Cài đặt
1. Thiết bị Xiaomi / Redmi / POCO chạy **HyperOS** (Android 14–16) đã root và cài **LSPosed**.
2. Tải APK mới nhất tại mục [Releases](https://github.com/KreneNov/HyperPill/releases).
3. Bật **HyperPill** trong **LSPosed Manager**, kiểm tra phạm vi đã tích chọn **`SystemUI` (`com.android.systemui`)**.
4. **Khởi động lại máy** (nên reboot sạch thay vì kill `SystemUI` nhiều lần).
5. Mở ứng dụng **HyperPill** để tùy chỉnh và bấm **Đồng bộ ngay**.

---

## Author / Tác giả
- **Krene (Nguyễn Đăng Khánh)**
- GitHub: [github.com/KreneNov/HyperPill](https://github.com/KreneNov/HyperPill)
- License: [GNU General Public License v3.0](LICENSE)

Copyright (C) 2026 Krene (Nguyen Dang Khanh)

This program is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version. It is distributed WITHOUT ANY WARRANTY; see [LICENSE](LICENSE) for details.
