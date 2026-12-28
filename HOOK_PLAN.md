# HyperPill (MVP v1.0) — Bản đồ Phân tích & Kế hoạch Hook (Giai đoạn 1)

Tài liệu này tổng hợp toàn bộ cơ chế nội bộ của `MiuiSystemUI.apk` trên thiết bị mục tiêu **Xiaomi 14 (`houji`)** được đối chiếu **100%** từ 8 tệp Java dịch ngược trong thư mục `refs/` (`NotificationNumStateView.java`, `NotificationNumStateSection.java`, `NumStateViewAnimateExt.java`, `NotificationNumStateViewBinder.java`, `NotificationNumStateViewModel.java`, `NotificationNumStateAreaTouchHandler.java`, `MediaControlPanel.java`, `NotificationStackScrollLayoutController.java`).

> **Trạng thái:** Đang chờ duyệt trước khi khởi tạo dự án Gradle và viết mã nguồn Kotlin (Giai đoạn 2).  
> **Phạm vi module:** Chỉ móc vào `com.android.systemui` (`xposedscope`). Không sửa `refs/`, không đọc dữ liệu cá nhân từ `mi14_sysui/lockscreen_ui.xml`.

---

## 0. Tổng quan Ràng buộc Thiết bị & Kiến trúc Gắn View (Ground Truth — Xiaomi 14 `houji`)

| Thông số | Giá trị thực tế |
| :--- | :--- |
| Thiết bị / Độ phân giải | Xiaomi 14 (`houji`), `1200 x 2670` |
| Vùng cảm biến vân tay quang học (UDFPS / GXZW) | `udfpsBounds = Rect(491, 2282, 709, 2500)` |
| Giới hạn mép dưới viên thuốc | `bottom <= 2220px` (chừa tối thiểu `62px` phía trên `udfpsBounds.top = 2282`) |
| Tọa độ gốc `num_state_view` | `[339, 2610] – [861, 2670]` (đẩy lên `[352, 2139] – [848, 2196]` bằng `translationY`) |
| View xung đột cảm ứng | `UdfpsAccessibilityOverlayOverlappingTouchHandlingView` (`id/keyguard_long_press`, `0,0 – 1200,2670`) |

### Quyết định kiến trúc cốt lõi
1. **Hard Clamp tọa độ & vùng cảm ứng UDFPS:**
   - Đáy hiển thị thực trên màn hình của `HyperPillView` (`layoutBottom + translationY`) luôn bị kẹp cứng:
     `clampedTranslationY = min(computedTranslationY, 2220f - hyperPillLayoutBottom)`
   - `HyperPillView` chủ động từ chối (`return false`) mọi `MotionEvent` có `rawY > 2220f` hoặc `(rawX, rawY)` rơi vào `Rect(491, 2282, 709, 2500)` để đảm bảo **không bao giờ** chặn cảm biến vân tay quang học.
2. **Gắn `HyperPillView` làm view anh em (Sibling), tuyệt đối không làm con của `NotificationNumStateView`:**
   - Trong `refs/NotificationNumStateView.java` (`onLayout` L214, `onMeasure` L243), HyperOS kiểm tra cứng:
     ```java
     if (getChildCount() != 3) {
         return;
     }
     ```
     (`NotificationNumStateView` chỉ chấp nhận đúng 3 view con: `zenView`, `dividingLine`, `notificationCountView`).
   - Do đó, `HyperPillView` sẽ được `addView` trực tiếp vào `ConstraintLayout` (`id/keyguard_root_view`) cùng cấp với `NotificationNumStateView`, với cùng hệ neo đáy-giữa (`BOTTOM`, `START`, `END` nối vào parent `0`).
   - `NotificationNumStateView` gốc **không** bị xóa khỏi cây view, **không** bị ép `View.GONE`, và **không** gọi ngược `setAlpha(0f)` / `setNumStateAlpha(0f)` bên trong hook alpha (tránh đệ quy vô hạn và giữ nguyên `externalAlpha` / `numStateAlpha` gốc, vòng đời `RepeatWhenAttachedKt.repeatWhenAttached$default`, cũng như phép đo `getWidth()`/`getHeight()` trong `access$updateBound`). Khi `HyperPillView` đang hoạt động bình thường, ẩn hiển thị thực ở tầng vẽ bằng `numStateView.setClipBounds(Rect(0, 0, 0, 0))` (và gọi `setClipBounds(null)` để khôi phục ngay lập tức nếu hook cốt lõi gặp lỗi).
- **Nền Dark Glassmorphism sắc nét:** **Không** gọi `View.setRenderEffect(RenderEffect.createBlurEffect(...))` trên toàn bộ `HyperPillView` (sẽ làm mờ cả chữ và ảnh bìa bên trong). Thay vào đó dùng nền tối bán trong suốt tự vẽ (`cornerRadius = height / 2f`, viền `1dp` trắng ~15% alpha) và thử bật blur nền gốc HyperOS qua reflection (`setMiBackgroundBlurMode` / `setMiViewBlurMode` + `setMiBackgroundBlurRadius`) bọc trong `runCatching` với fallback an toàn.
- **Cấp ID & đồng bộ tọa độ màn hình tuyệt đối:** `HyperPillView` tự cấp ID bằng `View.generateViewId()`, đặt `constrainWidth`/`constrainHeight` trước khi nối `ConstraintSet`, dùng `getLocationOnScreen` + `event.rawX`/`event.rawY` cùng `OnLayoutChangeListener` để hard clamp `screenBottom <= 2220` và kiểm tra hit-test chính xác ngay từ lần layout đầu tiên.
3. **Xử lý xung đột Z-order với `id/keyguard_long_press`:**
   - Thêm `HyperPillView` vào `keyguard_root_view` **sau** `NotificationNumStateView` (và gọi `bringToFront()` nếu cần sau khi bind) cùng `translationZ = 202f` — đối chiếu trực tiếp từ `refs/NotificationNumStateViewBinder.java` (L926–L948), nơi HyperOS đặt `dividingLine.setTranslationZ(201.0f)` khi `isUseLowFingerprint == true` (và `applyNumStateViewShade(..., 200.0f, 1.0f)`).
   - Khi `HyperPillView` nhận `ACTION_DOWN` hợp lệ trong thân viên thuốc (và ngoài `udfpsBounds`), gọi ngay `parent?.requestDisallowInterceptTouchEvent(true)` và tiêu thụ chuỗi chạm (`return true`) để lớp `UdfpsAccessibilityOverlayOverlappingTouchHandlingView` (`id/keyguard_long_press`) không nuốt sự kiện và không kích hoạt nhầm chế độ nhấn giữ chỉnh sửa màn hình khóa.

---

## 1. Cách `NotificationNumStateView` được tạo, gắn vào `ConstraintLayout`, ẩn/hiện và cập nhật `translationY`

### 1.1. Khởi tạo & gắn `ConstraintLayout` (`NotificationNumStateSection`, `classes.dex`)
Đối chiếu từ `refs/NotificationNumStateSection.java`:
- **`addViews(ConstraintLayout constraintLayout)` (L36–L41):**
  - Inflate `R.layout.num_state_view` thành `NotificationNumStateView` (`R.id.num_state_view`) và gọi `constraintLayout.addView(notificationNumStateView)`.
- **`applyConstraints(ConstraintSet constraintSet)` (L44–L50):**
  - `constrainWidth(R.id.num_state_view, -2)` (`WRAP_CONTENT`)
  - `constrainHeight(R.id.num_state_view, -2)` (`WRAP_CONTENT`)
  - `connect(R.id.num_state_view, 4, 0, 4)` (`BOTTOM -> parent BOTTOM`)
  - `connect(R.id.num_state_view, 6, 0, 6)` (`START -> parent START`)
  - `connect(R.id.num_state_view, 7, 0, 7)` (`END -> parent END`)
  - Không có `bottomMargin` tĩnh ⇒ layout gốc nằm sát đáy màn hình `[339, 2610] – [861, 2670]`.
- **`bindData(ConstraintLayout constraintLayout)` (L53–L56):**
  - Gọi `NotificationNumStateViewBinder.bind(view, notificationNumStateViewModel, constraintLayout, this, touchHandler, animator, keyguardPanelViewController, context)`.
- **`removeViews(ConstraintLayout constraintLayout)` (L59–L61):**
  - Gọi `ExtensionsKt.removeView(constraintLayout, R.id.num_state_view)` — đây là điểm dọn dẹp đồng bộ `HyperPillView` khỏi `ConstraintLayout`.

### 1.2. Cơ chế ẩn/hiện, Alpha kép và Scale
Đối chiếu từ `refs/NotificationNumStateView.java`, `refs/NumStateViewAnimateExt.java`, `refs/NotificationNumStateViewModel.java`, `refs/NotificationNumStateViewBinder.java`:
- **Visibility cấp View (`View.VISIBLE = 0` / `View.INVISIBLE = 4`):**
  - `NotificationNumStateViewBinder` (`AnonymousClass4` → `C05741` case `5`, L191–L195) collect `viewModel.isNumStateViewVisible` (ánh xạ từ `statusBarStateControllerExt.statusBarState` trong `NotificationNumStateViewModel` L107–L111) và gọi `view.setVisibility(z ? 0 : 4)`.
- **Hai tầng Alpha nhân nhau (`externalAlpha * numStateAlpha`):**
  - `NotificationNumStateView.setAlpha(float f)` (L356–L362): lưu `this.externalAlpha = f` rồi gọi `super.setAlpha(f * this.numStateAlpha)`.
  - `NotificationNumStateView.setNumStateAlpha(float f)` (L380–L386): lưu `this.numStateAlpha = f` rồi gọi `super.setAlpha(this.externalAlpha * f)`.
  - `numStateAlpha` được điều khiển bằng Folme property `NumStateViewAnimateExt.NUM_STATE_ALPHA` (`AnonymousClass5` → `C05741` case `6`, L197–L232 & L800–L853), tổng hợp 6 Flow:
    1. `customButtonShowFlow` (hiện nút tùy chỉnh màn hình khóa khi nhấn giữ)
    2. `numStateViewNeedAnimWhenScreenOnOff` (hiệu ứng bật/tắt màn hình)
    3. `lockScreenMagazinePreViewVisibilityState` (Tạp chí màn hình khóa)
    4. `isDefaultLockScreenTheme`
    5. `isNotificationCountViewVisible`
    6. `touchHandler.onPressStateChanged`
    - Giá trị mục tiêu: `0.0f` (ẩn), `0.5f` (khi đang nhấn giữ hợp lệ), `1.0f` (hiển thị). Đồng thời gắn tag `R.id.skip_non_auth_alpha` = `!visible`.
- **Scale & TransitionAlpha theo Panel:**
  - `NotificationNumStateViewBinder` (`AnonymousClass10` → `C05741` case `1`, L155–L167) collect `viewModel.scaleAndAlpha` (`keyguardPanelViewController.scaleAndAlpha`, `Pair<Float, Float>`) để đặt `pivotX`, `pivotY`, `scaleX`, `scaleY`, và `setTransitionAlpha(float)`.
- **Ẩn/hiện từng view con:**
  - `NumStateViewAnimateExt.animateUpdateViewVisibility(View, IFolme, float, float, float, boolean, boolean)` (L131–L161) animate `ALPHA`, `SCALE_X`, `SCALE_Y` (Folme bezier 250ms, `0.2, 0.0, 0.2, 1.0`) và đổi visibility `0 ↔ 4` cho `zenView`, `dividingLine`, `notificationCountView`.
- **Màu sáng/tối & cấu hình:**
  - `setColorLight(boolean z)` (L364–L369) đổi `isColorLight` theo `viewModel.isColorLight` (kết hợp màu nền ảnh khóa) và gọi `updateColor()`.

### 1.3. Cơ chế cập nhật `translationY` (`extTranY + dragTranY`) & vùng chạm
Đối chiếu từ `refs/NotificationNumStateView.java` (L370–L378) và `refs/NotificationNumStateViewBinder.java` (L586–L630, L951–L968, L1327–L1393):
- HyperOS tách `translationY` thành hai thành phần cộng dồn:
  - **`setExtTranY(float f)` (L375–L378):**
    `this.extTranY = f; setTranslationY(f + this.dragTranY);`
    - Được gọi từ `NotificationNumStateViewBinder.access$updateNumStateViewTranY(...)` (`AnonymousClass16` → `C05761` case `default`, L951–L968 & L1352–L1393) khi collect `StateFlow` từ `keyguardPanelViewController.nsslLockYPosition$delegate.getValue()` (kiểu `Triple<Integer, ?, Integer>`):
      - Nếu `triple.first != 0`: `setExtTranY(-(screenHeight - triple.first))` (đẩy từ đáy `2670` lên vị trí hiển thị `[352, 2139] – [848, 2196]`).
      - Nếu `triple.first == 0`: `setExtTranY(-((triple.third - view.getHeight()) / 2))`.
    - Ngay sau `setExtTranY`, HyperOS gọi `NotificationNumStateViewBinder.access$updateBound(view, viewModel)` (L1327–L1349) để cập nhật:
      - `viewModel._bound`: `Rect(left, top + (int) view.getExtTranY(), right, bottom + (int) view.getExtTranY())`
      - `viewModel._touchableRegion`: nới rộng bằng `rect.inset((-rect.width()) / 4, (-rect.height()) / 2)`
  - **`setDragTranY(float f)` (L370–L373):**
    `this.dragTranY = f; setTranslationY(this.extTranY + f);`
    - Được gọi từ `NotificationNumStateViewBinder` (`AnonymousClass15` → `C05741` case `default`, L255 & L586–L630) khi collect `animator.dragTransY` (`setDragTranY(-dragTransY)`), tạo hiệu ứng trượt mượt lên trên khi người dùng kéo.
- **Chiến lược đồng bộ sang `HyperPillView`:**
  - Hook `after` cả `setExtTranY(float)` và `setDragTranY(float)` (cũng như `access$updateBound`) để cập nhật `translationY` của `HyperPillView` theo công thức:
    - Căn theo `numStateView.extTranY + numStateView.dragTranY` có bù sai khác chiều cao để tâm hoặc mép dưới trùng khớp thẩm mỹ với vị trí hệ thống.
    - Sau đó áp dụng hard clamp `min(targetTranslationY, 2220f - hyperPillView.bottom)` để đảm bảo tuyệt đối không bao giờ lấn xuống vùng vân tay `y = 2282`.

---

## 2. Cách bắt trạng thái số lượng thông báo và sự kiện chuyển đổi Thu gọn ↔ Bung danh sách thông báo

### 2.1. Số lượng thông báo đang thu gọn
- Trong `refs/NotificationNumStateViewModel.java` (L98–L102): `notificationNumRepositoryImpl.normalNotificationCount` (`ReadonlySynchronousStateFlow`) được ánh xạ sang `ReadonlyStateFlow normalNotificationCount` (giá trị khởi tạo mặc định `1`).
- Trong `refs/NotificationNumStateViewBinder.java` (`AnonymousClass3` → `C05741` case `4`, L185–L189): gán `view.notificationCount = count` và gọi `view.updateNotificationCountView()`.
- **Điểm đọc chính xác:**
  - Hook `after` trên `NotificationNumStateView#updateNotificationCountView()` (L407–L422): đọc trực tiếp field `notificationCount` (`int`) và `isNotificationCountViewVisible` (`boolean`).
  - Hook `after` trên `NotificationNumStateView#updateZenViewText()` (L478–L489): đọc field `isZenModeEnabled` (`boolean`) khi cần biết trạng thái Không làm phiền.

### 2.2. Sự kiện chuyển đổi Thu gọn (Collapsed NumState) ↔ Bung danh sách thông báo (Expanded Stack)
- Trong `refs/NotificationNumStateViewBinder.java` (`AnonymousClass2` → `C05741` case `3`, L171–L183 & L729–L746):
  - Flow kết hợp `viewModel.isNotificationCountViewVisible` và `((NotificationContainerViewModel) viewModel.notifContainerViewModel.get()).isFlingAnimating` (bỏ qua phát `true` trong khi đang fling, sau đó `distinctUntilChanged` + `debounce(100L)`).
  - Gán `view.isNotificationCountViewVisible = visible` rồi gọi `view.updateNotificationCountView()`.
- **Quy tắc suy luận trạng thái thu gọn / bung:**
  - Khi `notificationCount > 0`:
    - `isNotificationCountViewVisible == true` ⇒ thông báo đang **thu gọn** dưới dạng pill (hiển thị được `HyperPillView`).
    - `isNotificationCountViewVisible == false` ⇒ danh sách thông báo đã **bung hoàn toàn** (ẩn `HyperPillView` sạch sẽ).
  - Khi `notificationCount == 0` nhưng có **Media active**:
    - Kết hợp theo dõi `NotificationStackScrollLayoutController.mView.mIsExpanded` (đọc qua reflection bọc `runCatching`) và trạng thái mở rộng sau khi người dùng tương tác.

- **Tách bạch điều kiện ẩn viên thuốc để thẻ Nhạc vẫn hiện khi có 0 thông báo:**
  - **KHÔNG** dùng `numStateAlpha == 0f` làm điều kiện ẩn toàn bộ `HyperPillView` (vì khi `notificationCount == 0`, `numStateAlpha` cũng về `0f` sẽ làm mất thẻ Nhạc).
  - Quy tắc tổng hợp `shouldShowPill()`:
    1. **5 ngữ cảnh hệ thống bắt buộc ẩn (`isSystemContextAllowed`):** `barState == 1` (`KEYGUARD`), `isNumStateViewVisible == true`, `externalAlpha >= 0.15f`, `panelTransitionAlpha >= 0.15f`, `hideAmount < 0.05f`, `dozeAmount < 0.05f`, `!isCustomButtonShowing`, `magazineAlpha >= 0.85f`.
    2. **Trạng thái bung danh sách thông báo:** chỉ coi là đang bung khi `notificationCount > 0 && !isNotificationCountViewVisible` (nếu `notificationCount == 0`, `isNotificationCountViewVisible == false` là do không có thông báo chứ không phải đang bung stack).
    3. **Điều kiện nội dung:** `hasActiveMedia || (isNotificationCountViewVisible && notificationCount > 0)`.

### 2.3. Điều kiện tự động ẩn `HyperPillView` (5 ngữ cảnh hệ thống bắt buộc)

| Ngữ cảnh cần ẩn | Tín hiệu xác thực 100% từ `refs/` |
| :--- | :--- |
| 1. Mở khóa vào màn hình chính (`SHADE`) | `NotificationStackScrollLayoutController.mStateListener#onStateChanged(int i)` nhận `i != 1` (khác `KEYGUARD`, tức `0 = SHADE`) và/hoặc `viewModel.isNumStateViewVisible.getValue() == false` |
| 2. Kéo Trung tâm điều khiển / Shade (`SHADE_LOCKED`) | `mBarState == 2` (`SHADE_LOCKED`), hoặc `((NotificationPanelExpandController) mNsslControllerInjector.notificationExpandController.get()).visible` / `.appearance == true`, hoặc `scaleAndAlpha.second < 0.1f` |
| 3. Màn hình nhập PIN / Bouncer | `NotificationNumStateView.setAlpha(float)` (`externalAlpha → 0f`) và/hoặc `viewModel.scaleAndAlpha` (`Pair.second → 0f` / `transitionAlpha`) |
| 4. Vào AOD / Doze / Tắt màn hình | `NotificationStackScrollLayoutController#setHideAmount(float, float)` (`hideAmount > 0.01f`) và `mView.mAmbientState.mDozeAmount > 0.01f` |
| 5. Chỉnh sửa màn hình khóa / Tạp chí màn hình khóa | `viewModel.customButtonShowFlow.getValue() == true` hoặc `mNsslControllerInjector.magazineAlpha < 1.0f` |

---

## 3. Cách lấy dữ liệu Nhạc (`MediaSessionManager` chính + `MediaControlPanel` bổ trợ)

> **Cập nhật theo duyệt Giai đoạn 2:** Vì HyperOS có thể render `mi_media_controls` qua luồng riêng không đi qua AOSP `MediaControlPanel#bindPlayer`, nguồn dữ liệu Nhạc **chính** sẽ là Android SDK `MediaSessionManager` ngay trong tiến trình `com.android.systemui`:
> - `getActiveSessions(null)` + `addOnActiveSessionsChangedListener(...)` + `MediaController.Callback` (`onPlaybackStateChanged`, `onMetadataChanged`, `onSessionDestroyed`).
> - Ưu tiên session `STATE_PLAYING` / `STATE_BUFFERING`, sau đó đến `STATE_PAUSED` có tiêu đề hợp lệ; bỏ qua `STATE_NONE` / `STATE_STOPPED` / `STATE_ERROR`.
> - Trích xuất `title`, `artist` (fallback tên ứng dụng), `artwork` (`Bitmap` downscale <= 128px, fallback icon ứng dụng), `isPlaying`, `TransportControls.play()/pause()`, và `sessionActivity`.
> - Hook `MediaControlPanel#bindPlayer` & `#onDestroy` được giữ ở mức **bổ trợ tùy chọn** (graceful degradation) để chủ động gọi `refreshSessions()` và dự phòng `mMediaViewHolder.player` / `MediaData`.

Đối chiếu trực tiếp từ `refs/MediaControlPanel.java` (`com.android.systemui.media.controls.ui.controller.MediaControlPanel`, `classes2.dex`):

### 3.1. Vòng đời & điểm hook
- **`public final void bindPlayer(MediaData mediaData, String str)` (L314):** Được gọi mỗi khi SystemUI cập nhật metadata, playback action, device hoặc resumption của một player (`str` là player key).
- **`public final void onDestroy()` (L856):** Được gọi khi `MediaControlPanel` bị hủy; dùng để gỡ `MediaController.Callback` và xóa cache media nếu trùng key/panel đang giữ.

### 3.2. Ánh xạ từng trường dữ liệu

| Dữ liệu | Nguồn xác thực trong `refs/MediaControlPanel.java` | Cách lấy an toàn |
| :--- | :--- | :--- |
| Phiên media active | `mediaData.resumption` (L325), `this.mToken` (`MediaSession.Token`, L324), `this.mController` (`MediaController`, L332) | Chỉ coi là active khi `mediaData != null && !mediaData.resumption && mToken != null && mController != null` |
| Tiêu đề bài hát | `mediaData.song` (`CharSequence`, L601, L726) | Reflection bọc `runCatching`; cập nhật thêm từ `MediaMetadata.METADATA_KEY_TITLE` trong callback |
| Tên nghệ sĩ / App | `mediaData.artist` (`CharSequence`, L601, L726), `mediaData.app` (`String`, L397) | Fallback sang `mediaData.app` nếu `artist` rỗng |
| Ảnh bìa (Artwork) | 1) `this.mController.getMetadata()` (L134, L332) <br> 2) `Icon` artwork trên `mediaData` (L263, L818) <br> 3) `this.mMediaViewHolder.albumView` (`ImageView`, L628) | Ưu tiên lấy `Bitmap` tức thì từ `MediaMetadata` (`ALBUM_ART` / `ART` / `DISPLAY_ICON`); fallback đọc drawable từ `mediaData.artwork` (`Icon.loadDrawable(context)`) hoặc `mMediaViewHolder.albumView.getDrawable()` |
| Trạng thái Play / Pause | `public final boolean isPlaying()` (L836–L840): kiểm tra `mController.getPlaybackState().getState() == 3` (`PlaybackState.STATE_PLAYING`) | Gọi trực tiếp `isPlaying()` khi `bindPlayer`, đồng thời đăng ký `MediaController.Callback` (`onPlaybackStateChanged`, `onMetadataChanged`, `onSessionDestroyed`) để cập nhật realtime |
| Action nút Play / Pause | **Ưu tiên 1 (L160, L439–L479, L296):** `mediaData.semanticActions` (`MediaButton`) + ID lấy từ `MediaControlPanel.SEMANTIC_ACTIONS_COMPACT.get(0)` (phần tử 0 luôn là `R.id.actionPlayPause`, không cần đoán resource ID!) → `getActionById(playPauseId)` → `MediaAction.icon` (`Drawable`) & `MediaAction.action` (`Runnable`) <br> **Ưu tiên 2 (SDK):** `this.mController.getTransportControls().pause()` / `.play()` | Khi người dùng bấm nút Play/Pause trên `HyperPillView`, gọi `action.action.run()` trước; nếu null hoặc lỗi thì fallback `transportControls.pause()/play()` |
| Mở ứng dụng nhạc (tuỳ chọn fallback) | `this.mMediaViewHolder.player` (`TransitionLayout`, L336–L345) | Nếu đang ở chế độ Nhạc mà không có thông báo thu gọn để bung, có thể gọi `player.performClick()` (tái sử dụng `clickIntent` & `mActivityStarter` gốc) |

> **Lưu ý về đa player:** Khi có nhiều `MediaControlPanel` (nhiều app phát nhạc), ưu tiên giữ player đang `isPlaying() == true`; nếu không player nào đang phát thì giữ player active mới nhất (`!resumption`) được `bindPlayer`.

---

## 4. Cách xử lý chạm/vuốt trên `NotificationNumStateAreaTouchHandler` và cơ chế mở rộng stack với `NotificationStackScrollLayoutController`

### 4.1. Phân tích `NotificationNumStateAreaTouchHandler` (`classes3.dex`)
Đối chiếu từ `refs/NotificationNumStateAreaTouchHandler.java`:
- **Hằng số ngưỡng (L51–L52, L335):**
  - `SWIPE_DISTANCE_THRESHOLD = SystemProperties.getInt("debug.sysui.notif.num_state_swipe_thresh", 300)` (px)
  - `SWIPE_VELOCITY_THRESHOLD = SystemProperties.getInt("debug.sysui.notif.num_state_velocity_thresh", 1000)` (px/s)
  - `touchSlop` lấy từ `MiuiConfigurationRepositoryImpl.scaledTouchSlop`.
- **`initOnDown(MotionEvent)` (L350–L378):**
  - Kiểm tra `x` nằm trong `[affordanceWidth, widthPixels - affordanceWidth]`, `numStateViewModel.isClickable == true`, và `(x, y)` nằm trong `Rect` `numStateViewModel.touchableRegion`.
  - Nếu thỏa: đặt `isDownInNumStateArea = true`, phát `true` vào `_onPressStateChanged`.
- **`onInterceptTouchEvent(MotionEvent)` (L380–L427):**
  - `ACTION_DOWN`: gọi `initOnDown(event)`, trả về `null`.
  - `ACTION_MOVE`: nếu `|dx| > touchSlop || |dy| > touchSlop`, đặt `pendingClick = false`, `handledByNumState = (|dy| > |dx| && dy < 0f)`, `acceptY = event.getY()`. Trả về `Boolean.TRUE` khi `handledByNumState == true`.
  - `ACTION_UP`: đặt `_onPressStateChanged = false`. Nếu `pendingClick == true`, launch coroutine trên `this.scope` để `emit(Unit.INSTANCE)` vào `_onClicked` và trả về `Boolean.TRUE`.
- **`onTouchEvent(MotionEvent)` (L429–L460):**
  - Khi `isDownInNumStateArea && handledByNumState == true`:
    - `ACTION_MOVE`: ghi `VelocityTracker`, phát tiến độ `dy / -SWIPE_DISTANCE_THRESHOLD` vào `_onMove` (làm nguồn `dragTransY`), và phát `_onSwiped` nếu `dy < -300`.
    - `ACTION_UP`: tính vận tốc `computeCurrentVelocity(1000)`, phát `_onReleased(yVelocity)`, phát `_onSwiped` nếu `!swiped && yVelocity < -1000`.
- **Hạn chế quan trọng của `SharedFlowImpl` (L336–L340):**
  - `_onClicked`, `_onSwiped`, `_onMove`, `_onReleased` đều được tạo bằng `SharedFlowKt.MutableSharedFlow$default(0, 0, null, 7)` (`replay = 0`, `extraBufferCapacity = 0`).
  - Vì vậy **không** dùng `tryEmit()` từ bên ngoài (sẽ luôn trả về `false`). Bắt buộc phải kích hoạt qua `NotificationNumStateView#performClick()` hoặc đẩy `MotionEvent` vào `onInterceptTouchEvent` / `onTouchEvent` để chính `touchHandler` dùng `BuildersKt.launch$default(this.scope, ...)` suspend-emit!

### 4.2. Đường ống mở rộng danh sách thông báo gốc (`listenForGoingToList`)
Đối chiếu từ `refs/NotificationNumStateViewBinder.java` (`AnonymousClass13`, L483–L537):
- HyperOS hợp nhất (`FlowKt.merge`) **3 nguồn** để kích hoạt mở rộng stack thông báo:
  1. `view.setOnClickListener(...)` trên `NotificationNumStateView` (chỉ gắn khi `viewModel.isClickable == true`).
  2. `touchHandler.onClicked`.
  3. `touchHandler.onSwiped`.
- Khi một trong ba phát tín hiệu, `NotificationNumStateViewBinder$listenForGoingToList$3` thực hiện chuyển đổi từ trạng thái thu gọn sang danh sách thông báo bung đầy đủ.

### 4.3. Thiết kế điều phối cảm ứng giữa `HyperPillView` và `NotificationNumStateAreaTouchHandler`
1. **Ngăn `touchHandler` cướp sự kiện của viên thuốc:**
   - Hook `before` trên `onInterceptTouchEvent(MotionEvent)` và `onTouchEvent(MotionEvent)`: nếu `HyperPillView` đang hiển thị, tọa độ `MotionEvent` nằm trong bounds thực tế của `HyperPillView`, và sự kiện **không** mang cờ nội bộ `isForwardingEvent == true`, thì đặt `param.result = null` để nhường toàn bộ thao tác (bấm Play/Pause, vuốt ngang đổi thẻ) cho `HyperPillView`.
2. **Phân loại cử chỉ bên trong `HyperPillView`:**
   - **Bấm nút Play/Pause:** chỉ kích hoạt Play/Pause (không bung thông báo).
   - **Vuốt ngang (`|dx| > touchSlop && |dx| > |dy|`) khi có cả Nhạc và Thông báo:** chuyển thẻ Nhạc ↔ Thông báo với `SpringAnimation`.
   - **Chạm vào thân viên thuốc (Tap):** nếu có thông báo thu gọn (`numStateView.isNotificationCountViewVisible == true`), gọi `numStateView.performClick()` (kèm fallback gửi cặp `ACTION_DOWN` + `ACTION_UP` chuẩn hóa về tâm `touchableRegion` qua `touchHandler.onInterceptTouchEvent`).
   - **Vuốt lên trong phạm vi viên thuốc (`|dy| > touchSlop && dy < 0 && |dy| > |dx|`):** ủy quyền chuỗi `MotionEvent` (dịch tọa độ gốc vào tâm `touchableRegion`, bật cờ `isForwardingEvent = true`) sang `touchHandler.onInterceptTouchEvent` và `touchHandler.onTouchEvent` để tái sử dụng hiệu ứng `dragTransY` gốc của HyperOS. Nếu lúc `ACTION_UP` người dùng đã kéo vượt ngưỡng ngắn của viên thuốc (ví dụ `40dp`) mà chưa đủ `300px` của hệ thống, gọi bổ sung `numStateView.performClick()` để bung danh sách tức thì.

### 4.4. Vai trò của `NotificationStackScrollLayoutController` (`classes2.dex`)
Đối chiếu từ `refs/NotificationStackScrollLayoutController.java`:
- Trong **`setUpView()` (L1715–L1901):**
  - Gán `this.mLockscreenShadeTransitionController.nsslController = this` (L1832).
  - Gắn `NotificationContainerRefactorImpl` và `NotificationContainerViewModel` qua `NotificationContainerViewBinder$bind$listener$1` (L1891–L1897).
  - Khởi chạy `NotificationStackScrollLayoutControllerInjectorImpl$observeScrollState$1` (L1900) để đồng bộ trạng thái cuộn/mở rộng của HyperOS.
- Các điểm đọc/giám sát chính trong controller:
  - `updateNotificationsContainerVisibility(boolean z, boolean z2)` (L1915): bật/tắt độ hiển thị container thông báo thông qua `HIDE_ALPHA_PROPERTY` (360ms).
  - `setHideAmount(float f, float f2)` (L1672): theo dõi độ ẩn AOD/Doze (`mAmbientState.mHideAmount`).
  - `setOverExpansion(float f)` (L1697): cập nhật `mAmbientState.mOverExpansion` và vị trí stack.
  - `updateAlpha()` (L1903): tổng hợp alpha của stack (`mMaxAlphaForKeyguard`, `mNsslControllerInjector.magazineAlpha`).
  - `mStateListener` (`NotificationStackScrollLayoutController$7`, L418–L485): theo dõi `onStateChanged(int)` (`1 = KEYGUARD`, `2 = SHADE_LOCKED`, `0 = SHADE`) và `onStatePostChange()`.

---

## 5. Danh sách chính xác Class + Method Signature dự kiến Hook

Toàn bộ tên class, tên hàm, kiểu tham số và kiểu trả về dưới đây được trích xuất **nguyên bản** từ 8 tệp trong `refs/`. Mọi hook trong Giai đoạn 2 sẽ bọc `runCatching { ... }.onFailure { log("[HyperPill] ...") }` và tự động khôi phục alpha của `NotificationNumStateView` gốc nếu hook cốt lõi thất bại.

| # | Class đầy đủ | Dex | Method Signature (JVM/Xposed) | Kiểu hook | Mục đích & Fallback |
| :-: | :--- | :---: | :--- | :---: | :--- |
| 1 | `com.android.keyguard.blueprint.NotificationNumStateSection` | `classes.dex` | `addViews(androidx.constraintlayout.widget.ConstraintLayout): void` | `after` | Gắn `HyperPillView` làm sibling trong `keyguard_root_view` với Z-order cao hơn `id/keyguard_long_press` (`translationZ = 202f`) |
| 2 | `com.android.keyguard.blueprint.NotificationNumStateSection` | `classes.dex` | `applyConstraints(androidx.constraintlayout.widget.ConstraintSet): void` | `after` | Đồng bộ ràng buộc `BOTTOM`, `START`, `END` nối parent `0` cho `HyperPillView` khi layout bị rebuild |
| 3 | `com.android.keyguard.blueprint.NotificationNumStateSection` | `classes.dex` | `bindData(androidx.constraintlayout.widget.ConstraintLayout): void` | `after` | Đảm bảo `HyperPillView` luôn nằm trên `id/keyguard_long_press` và liên kết đúng `num_state_view` sau bind |
| 4 | `com.android.keyguard.blueprint.NotificationNumStateSection` | `classes.dex` | `removeViews(androidx.constraintlayout.widget.ConstraintLayout): void` | `before` | Tháo và giải phóng tham chiếu `HyperPillView` sạch sẽ tránh leak |
| 5 | `com.miui.systemui.notification.view.viewbinder.NotificationNumStateViewBinder` | `classes3.dex` | `bind(com.miui.systemui.notification.view.NotificationNumStateView, com.miui.systemui.notification.view.viewmodel.NotificationNumStateViewModel, androidx.constraintlayout.widget.ConstraintLayout, com.android.keyguard.blueprint.NotificationNumStateSection, com.miui.systemui.notification.view.NotificationNumStateAreaTouchHandler, com.miui.systemui.notification.view.animator.NotificationNumStateAreaAnimator, com.android.keyguard.panel.KeyguardPanelViewController, android.content.Context): void` | `after` | Lưu `WeakReference` tới `NotificationNumStateView`, `NotificationNumStateViewModel`, `NotificationNumStateAreaTouchHandler`, `ConstraintLayout` |
| 6 | `com.miui.systemui.notification.view.viewbinder.NotificationNumStateViewBinder` | `classes3.dex` | `access$updateBound(com.miui.systemui.notification.view.NotificationNumStateView, com.miui.systemui.notification.view.viewmodel.NotificationNumStateViewModel): void` | `after` | Đồng bộ lại vị trí & kiểm tra hard clamp `bottom <= 2220px` sau mỗi lần HyperOS cập nhật bound |
| 7 | `com.miui.systemui.notification.view.NotificationNumStateView` | `classes3.dex` | `setExtTranY(float): void` | `after` | Đồng bộ `extTranY` từ `nsslLockYPosition` sang `HyperPillView.translationY` (có clamp `<= 2220px`) |
| 8 | `com.miui.systemui.notification.view.NotificationNumStateView` | `classes3.dex` | `setDragTranY(float): void` | `after` | Đồng bộ độ trượt `dragTranY` theo ngón tay sang `HyperPillView.translationY` (có clamp `<= 2220px`) |
| 9 | `com.miui.systemui.notification.view.NotificationNumStateView` | `classes3.dex` | `setAlpha(float): void` | `after` | Chỉ đọc và lưu `externalAlpha` gốc (phát hiện Bouncer/Panel fade); **không** gọi ngược `setAlpha(0f)`. Ẩn view gốc qua `setClipBounds(Rect(0, 0, 0, 0))` |
| 10 | `com.miui.systemui.notification.view.NotificationNumStateView` | `classes3.dex` | `setNumStateAlpha(float): void` | `after` | Chỉ đọc và lưu `numStateAlpha` gốc từ Folme (không dùng để ẩn toàn bộ `HyperPillView` khi `notificationCount == 0`); **không** gọi ngược `setNumStateAlpha(0f)` |
| 11 | `com.miui.systemui.notification.view.NotificationNumStateView` | `classes3.dex` | `updateNotificationCountView(): void` | `after` | Đọc `notificationCount` và `isNotificationCountViewVisible` (thu gọn vs bung) để cập nhật thẻ Thông báo & trạng thái hiển thị |
| 12 | `com.miui.systemui.notification.view.NotificationNumStateView` | `classes3.dex` | `updateZenViewText(): void` | `after` | Theo dõi `isZenModeEnabled` |
| 13 | `com.miui.systemui.notification.view.NotificationNumStateView` | `classes3.dex` | `setColorLight(boolean): void` | `after` | Điều chỉnh nhẹ độ tương phản chữ/viền glassmorphism theo độ sáng hình nền khóa |
| 14 | `com.miui.systemui.notification.view.NotificationNumStateView` | `classes3.dex` | `onDetachedFromWindow(): void` | `after` | Dọn state/animation khi view gốc rời window |
| 15 | `com.miui.systemui.notification.view.NotificationNumStateAreaTouchHandler` | `classes3.dex` | `onInterceptTouchEvent(android.view.MotionEvent): java.lang.Boolean` | `before` | Nhường thao tác chạm/vuốt ngang trên `HyperPillView` (bỏ qua nếu là sự kiện do `HyperPillView` chủ động ủy quyền để tránh vòng lặp) |
| 16 | `com.miui.systemui.notification.view.NotificationNumStateAreaTouchHandler` | `classes3.dex` | `onTouchEvent(android.view.MotionEvent): java.lang.Boolean` | `before` | Đồng bộ chặn tranh chấp chạm khi `HyperPillView` xử lý Play/Pause hoặc vuốt ngang đổi thẻ |
| 17 | `com.android.systemui.media.controls.ui.controller.MediaControlPanel` | `classes2.dex` | `bindPlayer(com.android.systemui.media.controls.shared.model.MediaData, java.lang.String): void` | `after` | Trích xuất tiêu đề, nghệ sĩ, ảnh bìa, trạng thái `isPlaying()`, nút Play/Pause semantic action (`SEMANTIC_ACTIONS_COMPACT.get(0)`) và gắn `MediaController.Callback` |
| 18 | `com.android.systemui.media.controls.ui.controller.MediaControlPanel` | `classes2.dex` | `onDestroy(): void` | `before` | Gỡ `MediaController.Callback` và xóa media state nếu player đang hiển thị bị hủy |
| 19 | `com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutController` | `classes2.dex` | `setUpView(): void` | `after` | Lưu `WeakReference` controller, đọc `mStateListener` runtime và hook `onStateChanged(int)` / `onStatePostChange()` nếu chưa hook |
| 20 | `com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutController` | `classes2.dex` | `setHideAmount(float, float): void` | `after` | Cập nhật cờ ẩn AOD/Doze (`hideAmount`, `mAmbientState.mDozeAmount`) |
| 21 | `com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutController` | `classes2.dex` | `updateNotificationsContainerVisibility(boolean, boolean): void` | `after` | Theo dõi thay đổi hiển thị container thông báo |
| 22 | `com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutController` | `classes2.dex` | `updateAlpha(): void` | `after` | Đọc `mNsslControllerInjector.magazineAlpha` và `mBarState` để ẩn viên thuốc khi mở Tạp chí / rời Keyguard |
| 23 | `com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutController$7` *(lấy từ class runtime của `mStateListener`)* | `classes2.dex` | `onStateChanged(int): void` | `after` | Phát hiện tức thì `KEYGUARD (1)` vs `SHADE (0)` vs `SHADE_LOCKED (2)` |
| 24 | `com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutController$7` *(lấy từ class runtime của `mStateListener`)* | `classes2.dex` | `onStatePostChange(): void` | `after` | Đồng bộ lại visibility `HyperPillView` sau mỗi lần chuyển đổi trạng thái thanh trạng thái |

---

## 6. Ghi chú Bảo vệ An toàn (Anti-Crash Strategy cho Giai đoạn 2)
- Toàn bộ hook, reflection (`findField`, `getObjectField`, `callMethod`) và thao tác cập nhật View sẽ bọc trong `runCatching { ... }.onFailure { Log.e(TAG, ..., it) }` với tag thống nhất `[HyperPill]`.
- Các hook được phân loại:
  - **Cốt lõi (bắt buộc):** Nhóm `NotificationNumStateSection` (#1–#4), `NotificationNumStateViewBinder#bind` (#5), `NotificationNumStateView` (#7–#11). Nếu bất kỳ hook cốt lõi nào thất bại lúc init, module ghi log `[HyperPill]` và **không ẩn** `NotificationNumStateView` gốc của hệ thống.
  - **Tăng cường (tùy chọn graceful degradation):** Nhóm `MediaControlPanel` (#17–#18), `NotificationNumStateAreaTouchHandler` (#15–#16), `NotificationStackScrollLayoutController` (#19–#24). Nếu thất bại, module vẫn giữ nguyên thẻ Thông báo hoặc fallback sang giá trị an toàn mà tuyệt đối không làm crash `com.android.systemui`.
- Mọi thay đổi UI đều chạy trên `MainLooper` / `view.post { ... }` và hủy `MediaController.Callback` / `SpringAnimation` đúng lúc khi detach.

---

## 7. Nâng cấp kỹ thuật bản v1.1 (Sửa 4 lỗi thực tế trên Xiaomi 14 `houji`)

1. **Chống Focus Notification / Stack đè nửa trên viên thuốc:**
   - Thu gọn chiều cao `HyperPillView` xuống khoảng `96px–102px` (kiểu ColorOS 17 Now Bar), icon/padding đồng tâm và giới hạn `fontScale` (`includeFontPadding = false`).
   - Ưu tiên gắn `HyperPillView` vào `legacy_window_root` (`FrameLayout` cha của `keyguard_root_view`) ở ngay trên `shared_notification_container` với `translationZ = (max(keyguardRoot.z, sharedNotif.z) + 1f).coerceIn(1f, 32f)` (fallback về `keyguard_root_view` + `ConstraintSet` nếu không tìm thấy `shared_notification_container` đồng cấp).
   - Hạ neo nghỉ về `TARGET_PILL_SCREEN_BOTTOM = 2216f` (cách `udfpsBounds.top = 2282px` tới `66px`), vẫn giữ hard clamp tuyệt đối `<= 2220f`.
2. **Loại bỏ trùng lặp 2 trình phát nhạc (`mi_media_controls` / `MiuiMediaHeaderView`):**
   - Đối chiếu `refs/NotificationStackScrollLayoutController.java` (L93, L522, L746), tạm ẩn hiển thị thẻ nhạc gốc (`alpha = 0f` + `clipBounds = Rect(0,0,0,0)`, không đổi `visibility`/`layout`) khi `shouldSuppressMiMediaCard() == true` (trên Keyguard thu gọn có media, giữ ẩn cả lúc fade sang PIN Bouncer để tránh nháy đè nền mờ).
   - Chặn chạm/swipe vào thẻ nhạc đang ẩn qua `dispatchTouchEvent` (trên `MiuiMediaHeaderView` và `NotificationStackScrollLayout` khi điểm `ACTION_DOWN` không trúng child hiển thị khác) và `mNotificationCallback.getChildAtPosition(MotionEvent)`.
   - Khôi phục tức thì (`clipBounds = null`, `alpha = 1.0f`) khi bung danh sách thông báo, người dùng chủ động bung thẻ nhạc (0 thông báo), kéo Shade/Control Center, rời Keyguard hoặc vào chế độ fallback lỗi.
3. **Loại bỏ bóng ma khựng lại khi mở PIN Bouncer:**
   - Đồng bộ trực tiếp `liveAlpha = min(rawExternalAlpha, panelTransitionAlpha, keyguardRootAlpha, 1 - hideAmount, 1 - dozeAmount)` trong `ViewTreeObserver.OnPreDrawListener` và `renderNow()`.
   - Khi `liveAlpha < 0.98f`, hủy `alphaSpring` đang chạy và áp `alpha` tức thì (`ALPHA_VISIBLE_THRESHOLD = 0.02f`) để biến mất đồng bộ 100% với đồng hồ và nền khóa.
4. **Chống bật nhầm PIN Bouncer khi vuốt lên trên viên thuốc:**
   - Bỏ luồng đẩy raw `MotionEvent` lên `touchHandler` khi kéo; trong `HyperPillView.onTouchEvent`, giữ `requestDisallowInterceptTouchEvent(true)` xuyên suốt chuỗi cử chỉ trên chuỗi view cha.
   - Vuốt lên (`dy < -24dp && |dy| > |dx|`) chỉ tạo đàn hồi cục bộ trên `HyperPillView` rồi kích hoạt thẳng `numStateView.performClick()` (kèm fallback gửi cặp `ACTION_DOWN`/`ACTION_UP` chuẩn hóa trực tiếp vào `touchHandler.onInterceptTouchEvent`).
   - Khi đang ở thẻ Nhạc với 0 thông báo (hoặc không bung được stack sau `240ms`), khôi phục lại thẻ `mi_media_controls` gốc ngay trên màn khóa (`isMediaExpandedByUser = true`) hoặc mở ứng dụng nhạc khi chạm.
