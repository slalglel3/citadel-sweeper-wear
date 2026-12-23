# 성채 지뢰찾기 Wear (Citadel Sweeper Wear)

갤럭시 워치8(40mm `438×438` / 44mm `480×480`, Wear OS 6) 및 Wear OS 3~6 원형 스마트워치 전용 **100% 네이티브 Kotlin + Canvas** 오프라인 단독 구동 지뢰찾기 게임입니다.

## 아키텍처 선택 이유 (RCA)
- Wear OS 5/6 환경은 독립형 WebView(Capacitor) 구동을 안정적으로 지원하지 않으므로, **WebView 의존 0%** 순수 네이티브 Kotlin + 하드웨어 가속 `Canvas` + `AudioTrack` PCM 합성음으로 설계했습니다.
- `android.hardware.type.watch` 및 `com.google.android.wearable.standalone=true` 선언으로 폰 동반 앱 없이 워치 단독으로 실행됩니다.

## 주요 특징
- **원형 화면 기하 최적화**: 438×438 및 480×480 원형 디스플레이 코너 잘림 0% (단위 테스트 검증)
- **4개 난이도**: 마을 초소(`5×5`/4), 기사단 망루(`6×6`/6), 용의 성채(`7×7`/9), 마왕 지하성(`8×8`/13)
- **성기사 모드(방패 1회 보호)** / **클래식 모드**
- **디지털 베젤 확대/축소** (`100%–185%`) & 확대 시 **드래그 이동(Pan)**
- **길게 누르기 깃발 설치** + **열린 숫자 코드(주변 일괄 개방)** + **워치 햅틱 진동**
- **오프라인 무권한 보안**: `INTERNET` 권한 제거, `VIBRATE`만 사용, `allowBackup="false"`
- **지속 서명**: GitHub Actions Secrets 영구 키스토어(`apksigner` v1+v2 검증)

## 빌드 & 테스트
```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

## ADB 무선 설치 (갤럭시 워치8)
```bash
adb pair <워치IP>:<페어링포트>
adb connect <워치IP>:<연결포트>
adb install -r citadel-sweeper-wear-v1.0.0.apk
```
