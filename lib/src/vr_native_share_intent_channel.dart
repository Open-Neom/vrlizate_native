import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'vr_native_channels.dart';

/// Text payload shared into the host app via Android `ACTION_SEND`.
@immutable
class VrNativeSharedPayload {
  const VrNativeSharedPayload({required this.text, this.subject});

  final String text;
  final String? subject;

  static VrNativeSharedPayload? tryParse(Object? raw) {
    if (raw is! Map) return null;
    final text = raw['text']?.toString().trim() ?? '';
    if (text.isEmpty) return null;
    final rawSubject = raw['subject']?.toString().trim();
    return VrNativeSharedPayload(
      text: text,
      subject: (rawSubject != null && rawSubject.isNotEmpty) ? rawSubject : null,
    );
  }
}

/// Receives initial and live Android `ACTION_SEND` text shares over
/// `vrlizate/share_intent`.
class VrNativeShareIntentChannel {
  VrNativeShareIntentChannel({MethodChannel? channel})
    : _channel = channel ?? _defaultChannel;

  static const MethodChannel _defaultChannel = MethodChannel(
    VrNativeChannels.shareIntent,
  );

  final MethodChannel _channel;
  final StreamController<VrNativeSharedPayload> _controller =
      StreamController<VrNativeSharedPayload>.broadcast();
  bool _listening = false;

  Stream<VrNativeSharedPayload> get onSharedPayload => _controller.stream;

  /// Begins listening for live `onSharedText` deliveries and reads any pending
  /// cold-start share payload.
  Future<VrNativeSharedPayload?> start() async {
    if (!_listening) {
      _listening = true;
      _channel.setMethodCallHandler((call) async {
        if (call.method == 'onSharedText') {
          final payload = VrNativeSharedPayload.tryParse(call.arguments);
          if (payload != null && !_controller.isClosed) {
            _controller.add(payload);
          }
        }
      });
    }
    try {
      final initial = await _channel.invokeMethod<Object?>(
        'getInitialSharedText',
      );
      return VrNativeSharedPayload.tryParse(initial);
    } on MissingPluginException {
      return null;
    }
  }

  Future<void> dispose() async {
    if (_listening) {
      _channel.setMethodCallHandler(null);
      _listening = false;
    }
    await _controller.close();
  }
}
