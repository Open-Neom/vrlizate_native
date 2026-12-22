# vrlizate_native

![Arquitectura de vrlizate_native](doc/overview.png)

Plugin nativo oficial **Android (Kotlin) + iOS (Swift)** del **VRlizate SDK** (`v1.0.0`). Agrega en una sola dependencia todos los puentes nativos de hardware consumidos por `vrlizate_tracking`, `vrlizate_joystick`, `vrlizate_ble` y `vrlizate`: **ARCore 1.56 6DoF**, **MediaPipe manos 21 puntos**, **mandos LinYuvo KS31–53 y gamepads Bluetooth con giroscopio 6 ejes**, **CoreMotion 60–120 Hz** en iOS, **Android SAF cero-copias**, ajustes de sistema y *Share Intent*.

> Versión actual: **1.0.0**. Consulta [CHANGELOG.md](CHANGELOG.md). Cero dependencias internas del SDK (Capa 0): funciona *plug & play* en cualquier aplicación Flutter.

---

## ¿Qué incluye y cuándo usarlo?

- **ARCore 1.56 6DoF + Profundidad + Passthrough (Android):** `VrSpatialTrackingPlugin.kt` alimenta `vrlizate/spatial_tracking` con pose 6DoF, detección de planos y oclusión real de manos.
- **Visión de manos 21-pt, cuerpo y QR (Android + iOS):** MediaPipe `HandLandmarker` + ML Kit en Android (`VrVisionInferencePlugin.kt`) y Apple `Vision` nativo en iOS (`VrVisionInferencePlugin.swift`).
- **Mandos físicos Plug & Play (Android):** `VrHardwareControllerPlugin.kt` + `VrSplitControllerMatcher.kt` fusionan automáticamente pares de 2 manos (**LinYuvo KS31 / KS42 / KS52 / KS53**, Nintendo Switch Joy-Con L+R), gamepads con giroscopio 6 ejes (DualSense/DualShock/Switch Pro) y mini controles VR-PARK.
- **Giroscopio de cabeza corregido 60–120 Hz (iOS):** `VrHeadMotionPlugin.swift` ejecuta una sesión CoreMotion independiente sin colisionar con `sensors_plus`.
- **Utilidades nativas de plataforma y Android ADPF:** `VrDeviceCapabilitiesPlugin.kt` (tasa de refresco, banda Wi-Fi 5 GHz, estado térmico, **Android ADPF** `PowerManager.getThermalHeadroom(10)` en API 30+ y sesiones `PerformanceHintManager` en API 31+), `VrUltrasonicSonarPlugin.kt` (sonar acústico experimental), `VrSafDescriptorPlugin.kt` (`content://` → `fd:` sin copiar archivos) y canales `vrlizate/system_settings` + `vrlizate/share_intent`.

---

## Instalación

```yaml
dependencies:
  vrlizate_native: ^1.0.0
```

### Enlace opcional de teclas/mandos físicos en `MainActivity.kt` (Android)

Al agregar `vrlizate_native`, el plugin registra automáticamente todos los canales en `onAttachedToActivity`. Para reenviar además eventos de mandos Bluetooth/USB, ciclo de vida ARCore y *Share Intents* en vivo, añade 5 líneas en tu `MainActivity.kt`:

```kotlin
import com.vrlizate.native_plugin.VrlizateNativePlugin

class MainActivity : FlutterActivity() {
    override fun onResume() { super.onResume(); VrlizateNativePlugin.onResume() }
    override fun onPause() { VrlizateNativePlugin.onPause(); super.onPause() }
    override fun dispatchKeyEvent(e: KeyEvent) =
        VrlizateNativePlugin.dispatchKeyEvent(e) || super.dispatchKeyEvent(e)
    override fun dispatchGenericMotionEvent(e: MotionEvent) =
        VrlizateNativePlugin.dispatchGenericMotionEvent(e) || super.dispatchGenericMotionEvent(e)
    override fun onNewIntent(intent: Intent) {
        if (!VrlizateNativePlugin.onNewIntent(intent)) super.onNewIntent(intent)
    }
}
```

---

## Ejemplos de implementación

Consulta los 3 escenarios verificables en [example/vrlizate_native_example.dart](example/vrlizate_native_example.dart).

### 1. Abrir ajustes nativos de Bluetooth o Wi-Fi desde el HUD de emparejamiento

```dart
import 'package:vrlizate_native/vrlizate_native.dart';

const settings = VrNativeSystemSettings();
await settings.open(VrNativeSettingsPage.bluetooth);
```

### 2. Abrir archivos `.vrlz` / `.vrlw` grandes en Android sin copiarlos (`VrNativeSafChannel`)

```dart
const saf = VrNativeSafChannel();
final lease = await saf.pickDocument(persistPermission: true);
if (lease != null) {
  print('Descriptor cero-copias listo: ${lease.spec} (${lease.byteLength} B)');
  await saf.closeLease(lease);
}
```

### 3. Recibir enlaces compartidos desde otras apps (`VrNativeShareIntentChannel`)

```dart
final shares = VrNativeShareIntentChannel();
final initial = await shares.start();
shares.onSharedPayload.listen((payload) {
  print('Texto compartido: ${payload.text}');
});
```

---

## Matriz de canales nativos incluidos

| Canal | Android (Kotlin) | iOS (Swift) | Consumidor SDK |
| --- | :---: | :---: | --- |
| `vrlizate/spatial_tracking` (+ `/poses`) | ARCore 1.56 | — | `vrlizate_tracking`, `vrlizate_ar` |
| `vrlizate/vision_inference` | MediaPipe + ML Kit | Apple Vision | `vrlizate_mudras`, `vrlizate_tracking` |
| `vrlizate/hardware_controller` (+ `/events`) | LinYuvo / HID / VR-PARK | — | `vrlizate_joystick` |
| `vrlizate/head_motion` (+ `/gyroscope`) | — | CoreMotion 60–120 Hz | `vrlizate` |
| `vrlizate/device_capabilities` | Sí (+ ADPF API 30/31+) | — | `vrlizate_tracking`, `vrlizate_scene`, `vrlizate_ble` |
| `vrlizate/ultrasonic_sonar` | Experimental | — | `vrlizate_tracking` |
| `vrlizate/saf_fd` | Android SAF | — | `vrlizate_apps` |
| `vrlizate/system_settings` & `share_intent` | Sí | Notificaciones | App host / `vrlizate_cinema` |

---

## Verificación

```sh
flutter pub get
flutter analyze
flutter test
```

## Licencia

Apache License 2.0 — consulta [LICENSE](LICENSE).
