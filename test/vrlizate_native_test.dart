import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:vrlizate_native/vrlizate_native.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('exposes canonical native channel names and verified controller profiles', () {
    expect(VrNativeChannels.spatialTracking, 'vrlizate/spatial_tracking');
    expect(VrNativeChannels.visionInference, 'vrlizate/vision_inference');
    expect(VrNativeChannels.hardwareController, 'vrlizate/hardware_controller');
    expect(VrNativeChannels.headMotion, 'vrlizate/head_motion');
    expect(
      VrNativeChannels.verifiedSplitControllerProfiles,
      containsAll(['linyuvo_ks31', 'linyuvo_ks42', 'linyuvo_ks52', 'linyuvo_ks53']),
    );
  });

  test('VrNativeSafChannel.parseLease validates canonical fd specs', () {
    final valid = VrNativeSafChannel.parseLease({
      'spec': 'fd:42/world.vrlz',
      'fd': 42,
      'size': 2048,
      'name': 'world.vrlz',
      'uri': 'content://com.android.externalstorage/world.vrlz',
    });
    expect(valid, isNotNull);
    expect(valid!.fd, 42);
    expect(valid.byteLength, 2048);

    expect(VrNativeSafChannel.parseLease({'spec': 'invalid', 'fd': 1}), isNull);
  });

  test('VrNativeSharedPayload parses shared text and ignores blanks', () {
    final parsed = VrNativeSharedPayload.tryParse({
      'text': '  https://youtu.be/0sv9x0DaWvs  ',
      'subject': 'Tour 360',
    });
    expect(parsed, isNotNull);
    expect(parsed!.text, 'https://youtu.be/0sv9x0DaWvs');
    expect(parsed.subject, 'Tour 360');
    expect(VrNativeSharedPayload.tryParse({'text': '   '}), isNull);
  });

  test('VrNativeSystemSettings handles mocked channel and MissingPluginException', () async {
    const channel = MethodChannel('vrlizate/system_settings_test');
    String? openedPage;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          if (call.method == 'open') {
            openedPage = call.arguments as String?;
            return true;
          }
          return null;
        });

    const settings = VrNativeSystemSettings(channel: channel);
    expect(await settings.open(VrNativeSettingsPage.bluetooth), isTrue);
    expect(openedPage, 'bluetooth');

    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
    expect(await settings.open(VrNativeSettingsPage.wifi), isFalse);
  });
}
