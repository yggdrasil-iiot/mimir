[![CI](https://github.com/yggdrasil-iiot/mimir/actions/workflows/ci.yml/badge.svg)](https://github.com/yggdrasil-iiot/mimir/actions/workflows/ci.yml)

Mimir (Mímir)는 Yggdrasil IIoT 거버넌스 포트폴리오의 노스바운드 **모델러**이자 **플랜트 읽기 측**이다. 현장에 이미 가동 중인 대상에서 스파인이 파악하는 정보는 모두 여기서 한 번 읽어 데이터로 발행한다. OPC-UA 타입 공간을 탐색해 Bifrost 거버넌스 게이트가 받아들이도록 AAS에 맞춘 기준 UDT 정의를 *도출/제안*한다. 설계 시점(design-time) 생산자이자 독립된 앱으로, 나머지 구성요소와는 공개된 데이터/와이어 계약으로만 결합한다 — **공유 코드 없음**(자체 값 타입 사용, Bifrost 의존성 없음).

## 거버넌스 스파인에서의 역할

```
                ┌─▶ Bifrost (govern) ─▶ Muninn (feed the UNS)    OPC-UA UDT derivation — built
Mimir (read) ───┼─▶ Tyr (author mappings) ─▶ Bifrost (govern)    Ignition snapshots — built; Tyr reads 1.0.0 and 1.1.0
                └─▶ Bifrost (reconcile governed vs current)      reconciliation — planned
```

입력 형식당 리더(reader)는 하나다. 현장에 이미 가동 중인 소스는 여기서만 해석하고 다른 곳에서는 해석하지 않으며, 다른 앱은 Mimir가 발행한 데이터를 소비한다. 첫 번째 벤더 인터프리터는 구현을 마쳤다: Ignition 8.3.10 REST `tags/export` JSON, 오프라인 입력; 해석 스냅샷 계약 1.1.0, 네임스페이스 `ignition83`, 규칙 버전 1.2.0, 인터프리터 0.3.0. Tyr (Týr)는 간선(edge) 접근(read/write/event)과 노드 상태를 포함해 계약 1.0.0과 1.1.0의 해석 스냅샷을 읽으며, Bifrost에는 자체 어댑터가 읽은 벤더 내보내기 파일을 비교하는 `gates model-reconcile`이 이미 있으며, Mimir의 해석 스냅샷을 입력으로 받는 Bifrost 조정(reconciliation)은 예정이다. [설계 노트](docs/VENDOR-INTERPRETATION.md)를 참고한다.

Mimir는 기준 모델 소유권의 *생산* 계층이고, **권한은 여전히 Bifrost에 있다**(받아들이기, 버전 관리, 공식 레지스트리 원장 역할). Mimir는 제안만 한다. 도출된 정의는 Bifrost 게이트의 거버넌스를 거치기 전까지 기준 정의가 아니다. 구체적으로 Mimir는 다음과 같이 동작한다.

1. Milo 클라이언트로 OPC-UA ObjectType(예: `MixerType`)의 `HasComponent` 멤버, 각 멤버의 DataType, `EURange` 공학 범위(engineering-range) 속성(있는 경우)을 **탐색**한다.
2. 기준 `UdtDefinition`(AAS 서브모델 정렬: 멤버별 `name`, `type`, `semanticId`, `range`)을 **도출**해 compact JSON으로 기록한다.
3. 호환성 거버넌스(받아들이기 + 승격, 또는 호환성을 깨는 재도출 거부)를 위해 이 JSON을 Bifrost의 **`gates schema`**로 넘긴다.

## 빌드

```bash
mvn install        # Java 17; shades an executable target/mimir.jar
```

## 실행

```bash
# Browse a live OPC-UA type node and derive a canonical definition to <outFile>
java -jar target/mimir.jar derive <endpoint> <nsUri> <typeBrowseName> <templateRef> <version> <outFile> \
     [--omit <member>]

# Interpret an Ignition 8.3.10 tag export and write snapshot documents to <outDir>
java -jar target/mimir.jar ignition-interpret <export.json> <name> <outDir> --product-version <v>

# Score an Ignition 8.3.10 tag export against an evaluation key
java -jar target/mimir.jar ignition-score <export.json> <key.json> --product-version <v> [--details]
```

`--omit <member>`는 멤버를 일부러 제외한다(Bifrost의 호환성 파괴 변경 거부인 `member.removed`를 시험하는 테스트 훅). 원본 그대로 도출하는 경로에서는 절대 쓰지 않는다.

`ignition-interpret`는 계약과 핀(pin)을 검증하고, 프로파일 제한을 적용하며(16 MiB, 노드 100,000개, 또는 폴더/UDT 깊이 64를 초과하는 내보내기 파일은 `ignition.limit-exceeded`로 거부한다), `source-bundle.json`, `interpretation-profile.json`, `interpretation-snapshot.json`을 기록한다. 내보내기 파일의 수정 시각을 수집 타임스탬프(acquisition timestamp)로 기록한다.

`ignition-interpret`와 `ignition-score` 모두 내보내기 제공자가 명시한 Ignition 버전을 전달하는 `--product-version <v>` 옵션이 필수다. `tags/export` JSON에는 게이트웨이 버전이 들어 있지 않으므로, Mimir는 버전을 관측할 수 없으며 전달받은 값을 근거가 `stated-by-provider`인 `version` 제품 클레임(product claim)으로 기록한다. 프로파일의 `unknownVersionPolicy: reject` 정책에 따라 옵션을 생략하면 `ignition.version-unknown`으로 거부하고, 프로파일 목록(현재 `8.3.10`만 포함)에 없는 버전을 지정하면 `ignition.version-unsupported`로 거부한다. 두 경우 모두 아무 파일도 기록하거나 채점하지 않는다.

`ignition-score`는 생성된 문서를 검증하고 정답 키(answer key)와 비교해 범주별 예상(expected)/일치(matched)/누락(missing)/초과(extra) 건수와 재현율(recall)·정밀도(precision)를 출력한다. `--details`는 개별 불일치 행을 표시한다.

## 사전 점검(preflight)

```bash
java -jar target/mimir.jar preflight <submissionDir> <endpoint> <report.json> [--server <connection label>] [--keystore <client.p12>] [--server-certificate <server.der>]
```

Tyr가 내보내고 Bifrost가 승인하는 매핑 제출 폴더를 승인 전에 실행 중인 OPC UA 서버와 대조한다. 잘못된 주소는 어차피 누군가 고쳐야 한다. 이 점검은 그 오류를 라인이 아니라 승인 전에 찾는다.

Read와 Browse만 보낸다. 값을 쓰거나 Method를 호출하지 않는다.

| 코드 | 찾는 것 |
| --- | --- |
| `preflight.namespace` | 서버에 없는 네임스페이스 |
| `preflight.node` | 노드가 없거나 Variable이 아님 |
| `preflight.type` | 값의 자료형이 정의와 다름 |
| `preflight.quality` | 상태가 Good이 아니거나 값이 없음 |
| `preflight.stale` | 소스 시각이 매핑의 `maxAgeMs`보다 오래되었거나 소스 시각이 없음 |
| `preflight.clock` | 서버 시계가 이 PC와 그 기준 이상 차이 남 |
| `preflight.method` | Method가 없거나, 지정한 객체의 구성 요소가 아니거나, 실행할 수 없음 |
| `preflight.method-inputs` | 선언된 입력이 다름(OPC 40450-1의 `SelectJoiningProcess` 포함) |
| `preflight.certificate` | 서버가 제출물에 적힌 인증서를 하나도 제시하지 않음 |
| `preflight.application-uri` | 애플리케이션 URI가 다름 |

보고서는 JSON 형식이며 `proposal.json`의 SHA-256을 담는다. 이 값은 Bifrost 검증이 출력하는 값과 같아서 승인자가 어떤 제출물을 점검했는지 확인할 수 있다. 제출 뒤 바뀐 파일은 거부한다.

`--keystore`를 생략하면 보안 없는 엔드포인트에 익명으로 붙는다. `--keystore`를 주면(PKCS12, 비밀번호는 환경 변수 `MIMIR_KEYSTORE_PASSWORD`) Basic256Sha256 SignAndEncrypt로 연결한다. 이때 제출물에 들어 있거나 `--server-certificate`로 지정한 서버 인증서만 신뢰한다.

제출물에 서버가 여러 개 적혀 있으면 `--server`에 연결 라벨을 주어 하나를 고른다.

종료 코드는 이상이 없으면 0, 이상을 찾으면 1, 점검을 진행할 수 없으면 2를 반환한다.

PC 한 대에서 Bifrost 시뮬레이터를 상대로 가상 공구 100대(신호 500개, Method 100개)를 점검했을 때 약 3초가 걸렸다.

## 인수 게이트

`scripts/run-mimir-gate.sh`는 Bifrost 시뮬레이터의 OPC-UA 서버를 기동하고, Mimir로 `MixerType`을 실시간 도출한 뒤, Bifrost의 `gates schema` jar를 실행해 게이트가 도출된 정의를 받아들여 승격하고 호환성을 깨는 재도출은 거부함을 증명한다. 공유 코드는 없다. 두 저장소는 빌드된 jar와 도출된 JSON 바이트로만 연동한다.

`scripts/run-p2-regression-gate.sh`는 `MI-01`과 `MI-02`의 Mimir 쪽을 검증하는 P2 회귀 게이트이며 CI의 마지막 단계에서 실행된다. `MI-01`에서는 두 차례 따로 도출한 JSON이 바이트 단위로 같고 고정된 Bifrost 스키마 사본 검증을 통과하며, Bifrost `gates schema --promote`가 호환되지 않는 타입 변경을 거부하는지 확인한다. `MI-02`에서는 Ignition 원본 SHA-256이 입력 매니페스트, 스냅샷, 번들과 일치하고 재빌드 결과가 고정 문서와 같으며, 변조되거나 깨진 전달 세트는 전달 파일 0개로 거부되는지 확인한다. 게이트는 고정 커밋(환경 변수 `BIFROST_COMMIT`으로 변경 가능)에서 Bifrost gates jar를 빌드하고, 스키마 사본이 Bifrost 파일과 바이트 단위로 같은지 대조한 뒤 테스트 12개를 모두 돌려 건너뛴 테스트도 실패로 처리하며 `SHA256SUMS`를 검증한다.

```sh
bash scripts/run-p2-regression-gate.sh
```

종료 코드는 0이면 통과, 1이면 실패, 3이면 `BLOCKED`이며, 동작하는 Python 3.8 이상이 없으면 `BLOCKED`로 끝나고 `PYTHON` 환경 변수로 인터프리터를 지정할 수 있다.

## 솔직한 범위

- 설계 시점의 저빈도 작업(OPC-UA 도출은 타입당 한 번, 벤더 해석은 전달받은 구성 스냅샷당 한 번)이며, 런타임 데이터 경로가 아니다.
- OPC-UA DataType은 Bifrost 게이트가 요구하는 정확한 문자열 어휘(`11→"Double"`, `1→"Boolean"`)로 재구성한다. `semanticId`는 로컬 IRI 규칙에 따라 합성한다(타입 노드에는 값이 없다). 합성한 로컬 IRI는 플레이스홀더일 뿐 전사 시맨틱 사전(enterprise semantic dictionary) 항목을 가리키는 포인터가 아니다. 이 사전은 Yggdrasil 외부에 있으며, `semanticId`를 사전 항목에 연결하는 기능은 구현하지 않았다.
- `range=null`(제약 없는 수치)은 타입 노드의 다른 제약 없는 수치와 구별할 수 없다. 차단/제약 의미는 설비 타입이 아니라 명세(spec) 측에 있다.
- 벤더 해석은 오프라인 설계 시점에 동작하며, 호출당 태그 내보내기 파일 하나를 처리한다. 폴더, UDT 상속, 오버라이드, 파라미터, 태그 소스(OPC, memory, expression, reference, derived, database), read/write/event 접근을 포함한 의존성, 알람 구성, 이벤트 스크립트 대상, 표현식 상태 분류를 해석해 해석 스냅샷 계약 1.1.0으로 출력한다.
- 표현식, 스크립트, SQL은 실행하지 않고 정적 구성으로 파싱·분류해 설계 시점의 읽기 전용 경계를 유지한다. 상세한 평가 지표와 매핑 명세는 [설계 노트](docs/VENDOR-INTERPRETATION.md)에 적혀 있다.

## 의존성

Eclipse Milo 1.1.8 (OPC-UA 클라이언트) · Jackson 2.17 · networknt json-schema-validator 1.5.1 (해석 계약 검증).

## 라이선스

[Apache License 2.0](LICENSE).
