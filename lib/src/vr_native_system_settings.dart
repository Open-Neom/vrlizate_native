import 'package:flutter/services.dart';

import 'vr_native_channels.dart';

/// System settings destinations supported by [VrNativeSystemSettings].
enum VrNativeSettingsPage { wifi, bluetooth, notifications }

/// Opens native OS Wi-Fi, Bluetooth, or Notification settings pages over
/// `vrlizate/system_settings`.
final class VrNativeSystemSettings {
  const VrNativeSystemSettings({MethodChannel? channel})
    : _channel = channel ?? _defaultChannel;

  static const MethodChannel _defaultChannel = MethodChannel(
    VrNativeChannels.systemSettings,
  );

  final MethodChannel _channel;

  Future<bool> open(VrNativeSettingsPage page) async {
    try {
      final result = await _channel.invokeMethod<bool>('open', page.name);
      return result ?? false;
    } on MissingPluginException {
      return false;
    }
  }
}
