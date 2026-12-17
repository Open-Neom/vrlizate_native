Pod::Spec.new do |s|
  s.name             = 'vrlizate_native'
  s.version          = '1.0.0'
  s.summary          = 'Native iOS Vision hand/pose inference and CoreMotion head gyroscope plugin for VRlizate SDK.'
  s.description      = <<-DESC
Native iOS Flutter plugin for VRlizate SDK supplying Apple Vision 21-point hand and pose inference,
independent 60-120 Hz CoreMotion corrected head gyroscope streams, and system settings navigation.
                       DESC
  s.homepage         = 'https://github.com/Open-Neom/vrlizate_native'
  s.license          = { :file => '../LICENSE' }
  s.author           = { 'Open Neom' => 'opensource@openneom.org' }
  s.source           = { :path => '.' }
  s.source_files     = 'Classes/**/*'
  s.dependency       'Flutter'
  s.platform         = :ios, '15.0'
  s.swift_version    = '5.0'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
end
