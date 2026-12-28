<img src="macos/ClipboardBridgeMac/ClipboardBridgeMac/Assets.xcassets/AppIcon.appiconset/icon_256.png" width="112" alt="ClipboardBridge 아이콘">

# ClipboardBridge

**Mac에서 복사하고 Galaxy에서 바로 붙여넣으세요. 반대로도 됩니다.**

ClipboardBridge는 Mac과 Galaxy 휴대폰 사이에서 텍스트, 이미지, 파일을 주고받는 앱입니다. 계정도, 중간 서버도 없습니다. 두 기기가 서로를 직접 확인하고 암호화해서 보냅니다.

> *Copy on your Mac, paste on your Galaxy phone, and the other way round. No account and no relay server: the two devices authenticate each other over Bluetooth and transfer over your local network with TLS 1.3. The app and the documentation are in Korean.*

## 할 수 있는 것

- **Mac → Galaxy**: Mac에서 텍스트나 이미지를 복사하면 휴대폰에서 바로 붙여넣을 수 있습니다. 파일은 창에 끌어다 놓거나 Finder에서 오른쪽 클릭해 보냅니다.
- **Galaxy → Mac**: 화면을 캡처하거나 사진을 찍으면 Mac에서 바로 붙여넣을 수 있습니다. 공유 메뉴와 빠른 설정 버튼으로 보낼 수도 있고, 공유 메뉴에서는 사진, 동영상, 문서 같은 파일을 여러 개 골라 한 번에 보낼 수 있습니다.
- **QR로 한 번만 연결**: Mac에 표시된 QR을 휴대폰으로 스캔하면 끝입니다. 다음부터는 자동으로 연결됩니다.
- **공유 기록**: 주고받은 내용을 7일 동안 각 기기에 암호화해 보관합니다. 다시 복사하거나 보내고, 이미지는 파일로 저장할 수 있습니다. Mac에서는 앨범으로 모아 보면서 여러 장을 한꺼번에 저장하거나 다른 앱으로 끌어다 놓을 수 있습니다.

## 필요한 것

| | 조건 |
| --- | --- |
| Mac | macOS 14 이상, 블루투스 |
| 휴대폰 | Android 10 이상 Galaxy, 블루투스 |
| 네트워크 | 이미지와 파일을 보내려면 두 기기가 같은 공유기에 연결돼 있어야 합니다. Mac은 유선이어도 됩니다. |

실제 기기로 확인한 조합은 **macOS 27(Apple 칩)과 Galaxy S23(Android 16)** 하나입니다. 다른 버전과 기종은 설치 조건만 맞춘 상태이니, 써 보고 문제가 있으면 이슈로 알려 주세요.

## 설치

[최신 버전](../../releases/latest)에서 두 파일을 내려받으세요. 두 앱은 같은 배포 페이지에 있는 것끼리 쓰세요. 한쪽만 바뀐 배포에서는 두 앱의 버전 번호가 다를 수 있습니다.

1. **Mac**: `ClipboardBridgeMac.zip`의 압축을 풀고 앱을 응용 프로그램 폴더로 옮깁니다.
2. **Galaxy**: `ClipboardBridge-Galaxy.apk`를 휴대폰에서 열어 설치합니다.

처음 열 때 보안 안내가 나올 수 있습니다. 해결 방법은 [사용 가이드](docs/user-guide.md#1-설치하기)에 있습니다.

## 처음 연결하기

1. Mac에서 ClipboardBridge를 열고 **QR 코드 보기**를 누릅니다.
2. 휴대폰에서 ClipboardBridge를 열고 **QR로 연결하기**를 눌러 스캔합니다.
3. 휴대폰이 묻는 권한을 허용합니다.

연결된 뒤 [자동으로 주고받기](docs/user-guide.md#3-자동으로-주고받게-하기)를 켜면 복사만 해도 전달됩니다.

## 안전하게 주고받는 방법

- QR에 든 비밀 값을 아는 기기끼리만 연결됩니다.
- 블루투스로 서로를 확인한 뒤, 같은 네트워크 안에서 TLS 1.3으로 보냅니다.
- 연결 정보는 Mac의 키체인과 Android Keystore로 보호합니다.
- 비밀번호 관리 앱이 비밀로 표시한 내용은 자동으로 보내지 않습니다.

어떤 정보를 어떻게 다루는지는 [개인정보 안내](PRIVACY.md)에 적었습니다.

## 알아 둘 점

- 휴대폰에서 **텍스트를 복사하는 것**은 자동으로 감지하지 못합니다. Android가 막고 있어서 공유 메뉴나 빠른 설정 버튼을 써야 합니다.
- 두 기기가 서로 다른 네트워크에 있으면 텍스트만 블루투스로 보낼 수 있습니다.
- 휴대폰 하나는 연결 정보를 하나만 가집니다. 다른 Mac과 연결하면 이전 Mac과의 연결은 끊깁니다.
- 텍스트는 한 번에 64KB(한글 약 2만 자)까지 보냅니다. 큰 이미지는 자동으로 줄여서 보냅니다. 파일은 하나에 1GB까지, 원본 그대로 보냅니다.
- 폴더는 보낼 수 없습니다. 압축해서 보내 주세요.

## 문서

- [사용 가이드](docs/user-guide.md): 설치, 연결, 설정, 문제 해결
- [개인정보 안내](PRIVACY.md): 저장하고 보내는 정보, 권한을 쓰는 이유
- [빌드와 배포](docs/building.md): 직접 빌드하고 테스트하는 방법
- 개발 문서: [구조](docs/architecture.md), [블루투스 규칙](docs/ble-protocol.md), [네트워크 전송 규칙](docs/lan-protocol.md)

## 라이선스

[MIT](LICENSE)
