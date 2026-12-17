import 'package:flutter/foundation.dart';
import 'package:vrlizate_native/vrlizate_native.dart';

/// Escenario 1: Inspeccionar todos los canales nativos y mandos verificados
/// registrados automáticamente por `vrlizate_native` en Android e iOS.
void scenarioInspectNativeChannels() {
  final channels = [
    VrNativeChannels.spatialTracking,
    VrNativeChannels.visionInference,
    VrNativeChannels.hardwareController,
    VrNativeChannels.headMotion,
    VrNativeChannels.deviceCapabilities,
    VrNativeChannels.safDescriptor,
  ];
  assert(channels.length == 6);
  assert(VrNativeChannels.verifiedSplitControllerProfiles.contains('linyuvo_ks31'));
  debugPrint(
    '[1] Canales nativos registrados (${channels.length}): ${channels.join(', ')}',
  );
}

/// Escenario 2: Parsear un descriptor SAF de cero copias (`fd:<n>/<nombre>`)
/// para abrir paquetes `.vrlz` / `.vrlw` grandes desde almacenamiento externo Android.
void scenarioParseSafDescriptorLease() {
  final lease = VrNativeSafChannel.parseLease({
    'spec': 'fd:19/expedition.vrlz',
    'fd': 19,
    'size': 8388608,
    'name': 'expedition.vrlz',
    'uri': 'content://com.android.providers.downloads/document/19',
  });
  assert(lease != null && lease.fd == 19);
  debugPrint(
    '[2] Lease SAF cero-copias: ${lease!.spec} '
    '(${(lease.byteLength / (1024 * 1024)).toStringAsFixed(1)} MiB)',
  );
}

/// Escenario 3: Procesar texto compartido por el usuario desde otra app Android
/// (`ACTION_SEND` -> p. ej. compartir un video 360° directo a tu app VR).
void scenarioParseSharedIntent() {
  final shared = VrNativeSharedPayload.tryParse({
    'text': 'Mira este recorrido 360 https://youtu.be/0sv9x0DaWvs',
    'subject': 'Recorrido Espacial 360°',
  });
  assert(shared != null && shared.subject == 'Recorrido Espacial 360°');
  debugPrint('[3] Share Intent recibido: "${shared!.subject}" -> ${shared.text}');
}

void main() {
  scenarioInspectNativeChannels();
  scenarioParseSafDescriptorLease();
  scenarioParseSharedIntent();
}
