import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'vr_native_channels.dart';

/// Opened Android Storage Access Framework (`content://`) zero-copy file
/// descriptor lease returned by [VrNativeSafChannel].
@immutable
class VrNativeSafLease {
  const VrNativeSafLease({
    required this.spec,
    required this.fd,
    required this.byteLength,
    required this.displayName,
    required this.contentUri,
  });

  /// Canonical descriptor spec (`fd:<number>/<displayName>`).
  final String spec;
  final int fd;
  final int byteLength;
  final String displayName;
  final Uri contentUri;
}

/// Dart client for Android's zero-copy Storage Access Framework descriptor
/// bridge (`vrlizate/saf_fd`), allowing apps to stream large `.vrlz`/`.vrlw`
/// files or ROMs without copying them into internal sandbox storage.
final class VrNativeSafChannel {
  const VrNativeSafChannel({MethodChannel? channel})
    : _channel = channel ?? _defaultChannel;

  static const MethodChannel _defaultChannel = MethodChannel(
    VrNativeChannels.safDescriptor,
  );

  final MethodChannel _channel;

  bool get isSupported =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

  Future<VrNativeSafLease?> openContentUri(
    Uri contentUri, {
    bool persistPermission = false,
  }) async {
    if (!isSupported || contentUri.scheme != 'content') return null;
    try {
      final raw = await _channel.invokeMapMethod<String, Object?>(
        'openContentUriFd',
        <String, Object?>{
          'uri': contentUri.toString(),
          'persistPermission': persistPermission,
        },
      );
      return parseLease(raw);
    } on MissingPluginException {
      return null;
    }
  }

  Future<VrNativeSafLease?> pickDocument({
    bool persistPermission = true,
  }) async {
    if (!isSupported) return null;
    try {
      final raw = await _channel.invokeMapMethod<String, Object?>(
        'pickDocumentFd',
        <String, Object?>{'persistPermission': persistPermission},
      );
      return parseLease(raw);
    } on MissingPluginException {
      return null;
    }
  }

  Future<bool> closeLease(VrNativeSafLease lease) async {
    if (!isSupported) return false;
    try {
      final closed = await _channel.invokeMethod<bool>(
        'closeFd',
        <String, Object?>{'fd': lease.fd},
      );
      return closed ?? false;
    } on MissingPluginException {
      return false;
    }
  }

  /// Validates a raw platform response map into an immutable [VrNativeSafLease].
  static VrNativeSafLease? parseLease(Map<String, Object?>? map) {
    if (map == null) return null;
    final spec = map['spec'];
    final fd = map['fd'];
    final size = map['size'];
    final name = map['name'];
    final uri = map['uri'];
    if (spec is! String ||
        fd is! int ||
        fd < 0 ||
        size is! int ||
        size < 0 ||
        name is! String ||
        uri is! String) {
      return null;
    }
    final parsedUri = Uri.tryParse(uri);
    if (parsedUri == null || !spec.startsWith('fd:')) return null;
    return VrNativeSafLease(
      spec: spec,
      fd: fd,
      byteLength: size,
      displayName: name,
      contentUri: parsedUri,
    );
  }
}
