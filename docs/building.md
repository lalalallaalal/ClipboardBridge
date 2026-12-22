# 빌드와 배포

## 준비

| | 확인한 버전 |
| --- | --- |
| Mac 앱 | Xcode 27.2, 최소 macOS 14 |
| Galaxy 앱 | Android SDK 37, JDK 17, 최소 Android 10(API 29) |

`android/local.properties`는 Android Studio로 `android/` 폴더를 한 번 열면 만들어집니다.

## 테스트

저장소 폴더에서 실행합니다.

```bash
cd android && ./gradlew :app:testDebugUnitTest :app:lintDebug
```

```bash
xcrun swift test --package-path macos/ClipboardBridgeMac
```

`xcrun`이 Xcode를 찾지 못하면 명령 앞에 `DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer`를 붙입니다.

휴대폰에서 도는 테스트는 아래처럼 실행합니다. `connectedAndroidTest`는 끝나면서 앱을 지워 기록과 연결 정보가 사라지므로 쓰지 않습니다. 끝난 뒤에는 앱에서 **연결 시작**을 눌러야 할 수 있습니다.

```bash
cd android && ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w com.lala.clipboardbridge.test/androidx.test.runner.AndroidJUnitRunner
```

## 설치 파일 만들기

두 앱은 통신 규칙을 함께 쓰므로 항상 같은 커밋에서 만듭니다.

```bash
cd android && ./gradlew :app:assembleRelease
```

```bash
xcodebuild -project macos/ClipboardBridgeMac/ClipboardBridgeMac.xcodeproj -scheme ClipboardBridgeMac -configuration Release -destination 'generic/platform=macOS' -derivedDataPath /tmp/ClipboardBridgeDerivedData ARCHS="arm64 x86_64" ONLY_ACTIVE_ARCH=NO CODE_SIGN_IDENTITY=- build
```

```bash
ditto -c -k --keepParent /tmp/ClipboardBridgeDerivedData/Build/Products/Release/ClipboardBridgeMac.app ClipboardBridgeMac.zip
```

결과물은 `android/app/build/outputs/apk/release/app-release.apk`와 `ClipboardBridgeMac.zip`입니다.

## 서명

- **Galaxy**: 지금 `release` 빌드는 각 컴퓨터의 개발용 키로 서명합니다. 공개 배포 전에는 전용 키로 바꿔야 합니다. 키가 달라지면 이미 설치된 앱을 업데이트할 수 없으므로, 처음 배포하기 전에 정하고 잃어버리지 않게 보관합니다. 키와 비밀번호는 저장소에 넣지 않습니다.
- **Mac**: Apple 개발자 계정 없이 임시 서명(ad hoc)만 합니다. 그래서 내려받은 사람이 처음 열 때 **그래도 열기**를 눌러야 합니다. 이 안내를 없애려면 개발자 ID 서명과 Apple 공증이 필요합니다.
