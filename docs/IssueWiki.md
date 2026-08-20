# 📁 트러블슈팅 & 기술적 의사결정
---

<details id="1-호가창-실시간성-개선--rest-polling--websocket--dirty-flag--redis-pipeline" style="margin-bottom: 24px; border: 1px solid rgba(128,128,128,0.3); border-radius: 6px; padding: 12px;">
<summary><span style="font-size:1.2em; font-weight:700">1. 호가창 데이터를 어떻게 실시간으로 반영할 것인가 — Polling VS WebSocket</span></summary>

브랜치: `refactor/S14P21B109-246-be/marketChangWebsocket`

**상황**

- 기존 호가창은 일정 주기로 Polling하는 방식. 
- 체결이 잦은 화면 특성상 Polling 주기만큼 실시간성이 떨어짐 
- 요청마다 주문 데이터를 다시 집계하다 보니 트래픽이 늘수록 응답 지연이 커지는 구조

**검토한 대안**

| 방식 | 장점 | 단점 |
|---|---|---|
| REST Polling 유지 | 구현 단순 | 주기만큼 실시간성 저하, 트래픽에 비례해 서버 부하 증가 |
| WebSocket + 매 체결마다 즉시 Push | 실시간성 최상 | 체결 폭주 시 Push도 폭주 → 서버·클라이언트 과부하 |
| ✅ **WebSocket + Dirty Flag 방식** (변경된 종목만 주기적 Push) | Push 빈도 상한 유지, 변경 없는 종목은 연산 생략 | Push 주기 튜닝 필요 |

**선택 이유**: Polling은 실시간성이 근본적으로 부족했고, 체결마다 즉시 Push하는 방식은 체결이 몰리는 순간 오히려 서버·클라이언트가 과부하로 죽을 위험이 있었다. Dirty Flag 방식은 두 문제를 동시에 피하면서 Push 빈도에 상한을 걸 수 있어 절충안으로 선택했다.

**선택 및 적용**

- REST Polling을 걷어내고 WebSocket 기반 Push 방식으로 전환. 
- 체결이 발생한 종목만 표시해두었다가 스케줄러가 주기적으로 재계산·Push하는 Dirty Flag 방식을 도입하고, Push 주기를 300ms → 100ms → 50ms까지 단계적으로 단축했다. 체결이 없는 종목은 화면이 멈춰 보이는 문제가 있어, 무체결 구간도 일정 주기로 강제 Push하도록 보완
- 호가 집계 시 매수/매도 주문 각각에 대해 Redis 조회를 반복 호출하던 N+1 패턴을 발견해, Redis Pipeline으로 한 번에 묶어 조회하도록 개선했다.

**결과**

- 체결 → WebSocket 반영 지연: **최대 50ms** 목표로 단축
- 무체결 구간 프리징 이슈 해결
- **Redis N+1 조회를 Pipeline 1회 호출로 축소**

</details>

<details id="2-봇-주문-대량-트래픽-처리--kafka-우회--redis-직접-쓰기--매칭-병렬화" style="margin-bottom: 24px; border: 1px solid rgba(128,128,128,0.3); border-radius: 6px; padding: 12px;">
<summary><span style="font-size:1.2em; font-weight:700">2. 대량 자동 주문 트래픽에서 WebSocket 연결 실패를 어떻게 없앨 것인가 — 단일 스레드 VS 멀티 스레드 + Redis Stream</span></summary>

브랜치: `refactor/S14P21B109-246-be/marketChangWebsocket`

**상황**

- 3초 주기 Polling → WebSocket 전환 후 Stress Test 진행
- WebSocket 연결 실패율 44% 발생
- 원인: 봇 주문 생성 로직이 단일 스레드로 병목
- 원인: 봇이 1초 단위로 대량 주문을 한 번에 쏟아내 연결 리소스 고갈

**검토한 대안**

| 방식 | 장점 | 단점 |
|---|---|---|
| 봇 주문 생성을 단일 스레드로 유지 | 구현 단순 | 순간적으로 대량 요청이 몰려 WebSocket 연결 리소스 고갈 |
| ✅ **봇 주문 생성을 독립적인 멀티 스레드로 분리 + Redis Stream으로 흘려보내기** | 순간 부하를 시간축으로 분산, 연결 리소스 고갈 방지 | 스레드/버퍼링 구조 설계 필요 |
| ✅ **처리 경로를 Kafka 기반 메시지 브로커로 묶어 서비스별 구독·배치 처리** | 각 소비 서비스가 자기 속도에 맞게 배치 처리 가능, 전체 부하 분산 | 메시지 브로커 계층 추가로 복잡도 증가 |

**선택 이유**: 단일 스레드 유지가 연결 실패율 44%의 직접적인 원인이었기 때문에 배제는 확정적이었다. 멀티 스레드 분리와 Kafka 브로커화는 서로 대체 관계가 아니라 보완 관계라 두 가지를 함께 적용했다 — 스레드 분리로 순간 폭주를 막고, Kafka로 그 뒤의 소비 단계까지 분산시켰다.

**선택 및 적용**

- 봇 주문 생성 로직을 독립적인 멀티 스레드로 분리
- 1초 단위로 뭉쳐서 쏘던 방식 → Redis Stream으로 흘려보내 순간 부하를 시간축으로 분산
- Kafka를 메시지 브로커로 활용해 서비스별 구독·배치 처리로 부하 분산
- 종목별 순차 처리하던 매칭 스케줄러도 병렬 처리로 전환

**결과**

- **WebSocket 연결 실패율 44% → 0%**
- 매칭 스케줄러 병렬화로 종목 간 처리 대기시간 편차 제거

</details>

<details id="3-redis-영속성-전략--rdb-스냅샷-비활성화--aof-전환" style="margin-bottom: 24px; border: 1px solid rgba(128,128,128,0.3); border-radius: 6px; padding: 12px;">
<summary><span style="font-size:1.2em; font-weight:700">3. Redis 영속성 전략을 어떻게 가져갈 것인가 — RDB Snapshot VS AOF</span></summary>

**상황**

- 호가/캐시용 Redis가 기본 설정인 RDB Snapshot 방식으로 동작
- RDB는 `fork()` 기반으로 특정 시점에 전체 데이터를 통째로 덤프
- 쓰기가 잦은 워크로드(50ms~300ms 주기 갱신)에서 Snapshot 시점마다 CPU/메모리 스파이크 발생 가능

**검토한 대안**

| 방식 | 장점 | 단점 |
|---|---|---|
| RDB Snapshot 유지 | 설정 단순, 기본값 | fork 시점 CPU/메모리 스파이크, Snapshot 간 데이터 유실 가능 |
| ✅ **AOF(Append Only File, everysec)** | 변경 사항만 순차 기록 → 스파이크 없음 | 파일 크기 관리(rewrite) 필요 |

**선택 이유**: 쓰기가 50ms~300ms 주기로 계속 들어오는 워크로드라, RDB의 fork 스파이크가 하필 트래픽이 몰리는 순간과 겹칠 위험이 컸다. AOF의 단점(파일 크기 관리)은 운영으로 충분히 대응 가능한 수준이라, 스파이크 제거 쪽을 우선했다.

**선택 및 적용**

- RDB Snapshot 비활성화, AOF(everysec) 방식으로 전환
- Redis는 캐시·실시간 상태 용도, 정합성의 Source of Truth는 Kafka → PostgreSQL
- 완전한 영속성보다 쓰기 워크로드 안정성을 우선

**결과**

- **fork 기반 Snapshot으로 인한 주기적 스파이크 제거**

</details>

<details id="4-이벤트-발행-정합성--db-트랜잭션과-kafka-발행-순서-문제" style="margin-bottom: 24px; border: 1px solid rgba(128,128,128,0.3); border-radius: 6px; padding: 12px;">
<summary><span style="font-size:1.2em; font-weight:700">4. DB 트랜잭션과 이벤트 발행 순서를 어떻게 보장할 것인가 (feat. TransactionalEventListener)</span></summary>

**상황**

- 창고(재고) 처리 로직에서 DB 저장과 Kafka 이벤트 발행을 같은 트랜잭션 메서드 안에서 함께 호출
- 커밋 전에 이벤트가 먼저 나가버릴 수 있는 구조
- 트랜잭션 롤백 시 "DB에는 반영 안 됐는데 Kafka에는 이미 나간" 정합성 문제 발생 가능

**검토한 대안**

| 방식 | 장점 | 단점 |
|---|---|---|
| 서비스 메서드 내부에서 즉시 발행 | 구현 단순 | 롤백 시에도 이벤트가 이미 나가버릴 수 있음 |
| ✅ **Spring ApplicationEvent + `@TransactionalEventListener(AFTER_COMMIT)`** | 트랜잭션 커밋 이후에만 발행 보장 | 이벤트/리스너 계층 추가 |

**선택 이유**: 즉시 발행 방식의 단점(롤백 후에도 이벤트가 이미 나간 상태)은 데이터 정합성이 깨지는 치명적인 문제라 감수할 수 없었다. 이벤트/리스너 계층이 하나 더 생기는 비용은 정합성 확보에 비하면 작다고 판단했다.

**선택 및 적용**

- 도메인 이벤트를 발행하되, 실제 Kafka Publish는 `@TransactionalEventListener(phase = AFTER_COMMIT)`에서 처리
- 트랜잭션이 실제로 커밋된 이후에만 이벤트가 나가도록 순서 보장

**결과**

- **트랜잭션 롤백 시 잘못된 이벤트가 Kafka로 나가는 경로 원천 차단**
- Spark/HDFS 등 다운스트림 컨슈머가 "실제로 커밋된 상태"만 수신하도록 보장

</details>

<details id="5-인증-구조--jwt--google-oauth--게스트-계정-연동" style="margin-bottom: 24px; border: 1px solid rgba(128,128,128,0.3); border-radius: 6px; padding: 12px;">
<summary><span style="font-size:1.2em; font-weight:700">5. 인증 구조를 어떻게 설계할 것인가 — Session VS JWT (feat. 게스트 로그인 + Google OAuth 연동)</span></summary>

**상황**

- 회원가입 없이 체험 가능한 게스트 로그인과 Google OAuth 소셜 로그인을 함께 지원해야 함
- 게스트로 시작한 계정이 이후 구글 계정으로 자연스럽게 승격되는 흐름 필요

**검토한 대안**

| 방식 | 장점 | 단점 |
|---|---|---|
| Session 기반 인증 | Spring Security 기본 지원 | 서버 확장 시 세션 공유 문제, Stateless 아키텍처와 배치 안 됨 |
| ✅ **JWT 기반 Stateless 인증** | 서버 확장에 유리, REST/WebSocket 인증에 재사용 가능 | 토큰 만료·재발급 정책을 직접 설계해야 함 |

**선택 이유**: Backend를 여러 대(HPA로 최소 2대 이상) 운영하는 구조라, Session 기반 인증의 "서버 확장 시 세션 공유 문제"가 이 프로젝트에서는 피할 수 없는 단점이었다. JWT는 그 문제 자체가 없고 REST/WebSocket 양쪽에 재사용할 수 있어 구조적으로 더 잘 맞았다.

**선택 및 적용**

- JWT 기반 인증 도입, `Authorization: Bearer` 헤더 검증 필터를 Security Filter Chain 앞단에 배치
- Google OAuth 로그인 시 (1) 기존 계정 연동 (2) 게스트 계정의 정식 계정 승격 (3) 신규 가입 세 경로 분기 처리
- 이미 연동된 구글 계정에 게스트로 재연동을 시도하는 충돌 케이스도 예외 처리
- OAuth 인가 요청은 Stateless 구조에 맞춰 세션 대신 쿠키 기반으로 저장

**결과**

- **게스트 로그인 → 소셜 로그인 승격까지 하나의 계정으로 이어지는 인증 흐름 완성**
- **알려진 개선 포인트**: Refresh Token 미구현(단일 장수명 Access Token), 로그인 성공 후 토큰을 URL Query Parameter로 전달하는 방식 — 향후 개선 과제로 인지하고 있음

</details>

<details id="6-cicd-파이프라인--무중단-배포-rolling-update" style="margin-bottom: 24px; border: 1px solid rgba(128,128,128,0.3); border-radius: 6px; padding: 12px;">
<summary><span style="font-size:1.2em; font-weight:700">6. 무중단 배포를 어떻게 구현할 것인가 — Recreate VS Rolling Update</span></summary>

**상황**

- Backend/Frontend/Infra/BigData가 한 저장소에 있는 모노레포 구조
- 매번 전체 모듈을 빌드·배포하면 파이프라인 시간이 오래 걸림
- 배포 중 서비스가 잠깐이라도 끊기면 게임 특성상 접속 중인 유저 경험 저하

**검토한 대안**

| 항목 | 대안 | ✅ 선택 | 선택 이유 |
|---|---|---|---|
| 빌드 범위 | 전체 모듈 항상 빌드 VS 변경분만 빌드 | **변경분만 빌드** | 변경된 디렉토리만 감지해 불필요한 빌드 스킵 |
| 배포 전략 | Recreate(전체 종료 후 재기동) VS Rolling Update | **Rolling Update** | Recreate는 배포 중 다운타임이 확정적으로 발생 — 게임 특성상 감수할 수 없는 단점이라 배제 |
| 배포 검증 | 이미지 Push만 하고 종료 VS Rollout 상태까지 확인 | **Rollout 상태까지 확인** | Push만 하고 끝내면 실제 반영 실패를 못 잡아 무중단 배포가 무의미해짐 |

**선택 및 적용**

- CI에서 변경된 디렉토리(backend/frontend)만 감지해 선택적으로 이미지 빌드·Push
- Kubernetes Deployment에 Rolling Update 전략 적용 (신규 Pod 준비 완료 후 기존 Pod를 하나씩 교체)
- Readiness/Liveness Probe로 트래픽 받을 준비된 Pod에만 요청 전달
- Rollout 완료 여부 확인 후에만 파이프라인 성공 처리

**결과**

- 변경된 모듈만 선택적으로 빌드해 파이프라인 시간 단축
- **Rolling Update + Readiness Probe 조합으로 배포 중 서비스 중단 없이 무중단 배포**

</details>

<details id="7-백엔드-테스트-전략--mockmvc-기반-통합-테스트" style="margin-bottom: 24px; border: 1px solid rgba(128,128,128,0.3); border-radius: 6px; padding: 12px;">
<summary><span style="font-size:1.2em; font-weight:700">7. 회귀를 어떻게 방지할 것인가 — MockMvc 통합 테스트 + JaCoCo 커버리지 게이트</span></summary>

**상황**

- 게스트 로그인 → 소셜 로그인 승격처럼 여러 분기가 얽힌 인증 흐름
- Security Filter Chain 순서에 민감한 구조라 코드 리뷰만으로 회귀를 잡기 어려움

**검토한 대안**

| 방식 | 장점 | 단점 |
|---|---|---|
| 수동 QA로만 검증 | 초기 구현 속도 빠름 | 회귀 재현·발견이 늦음, 필터 순서 문제는 특히 놓치기 쉬움 |
| 단위 테스트만 작성 | 빠른 피드백 | Filter Chain·Security 설정처럼 Context 전체가 얽힌 문제는 못 잡음 |
| ✅ **`@SpringBootTest` + `MockMvc` 통합 테스트** | 실제 Filter Chain·Security 설정까지 포함해 검증 | 단위 테스트보다 느림 |

**선택 이유**: 이 프로젝트에서 실제로 터졌던 회귀는 대부분 "필터 순서"처럼 Context 전체가 얽혀야 드러나는 문제였다. 수동 QA와 단위 테스트는 정확히 이 지점을 못 잡는다는 게 명확한 단점이라, 속도가 느리더라도 통합 테스트를 선택했다.

**선택 및 적용**

- 인증/회원가입/게스트-소셜 연동/재고 처리 등 핵심 흐름을 MockMvc 기반 통합 테스트로 작성
- CI 파이프라인에 JaCoCo 커버리지 검증 게이트 추가
- 테스트 커버리지 80% 미만이면 빌드·배포 단계로 넘어가지 않도록 구성

**결과**

- 인증 관련 리팩터링 시 필터 순서/분기 로직이 깨지면 테스트에서 바로 드러나는 안전망 확보
- **커버리지 80% 미만이면 파이프라인이 자동으로 실패하는 배포 게이트 확보**

</details>

<details id="8-k6-부하-테스트로-병목-찾기" style="margin-bottom: 24px; border: 1px solid rgba(128,128,128,0.3); border-radius: 6px; padding: 12px;">
<summary><span style="font-size:1.2em; font-weight:700">8. 실제 트래픽에도 안정적인가를 어떻게 검증할 것인가 — k6 부하 테스트</span></summary>

**상황**

- 호가창 API/WebSocket이 실제 동시 접속 트래픽에서 어떻게 반응하는지 코드 리뷰만으로는 알 수 없음

**검토한 대안**

| 방식 | 장점 | 단점 |
|---|---|---|
| 수동으로 여러 클라이언트 띄워서 확인 | 별도 도구 불필요 | 재현 불가능, 정량적 지표 없음, 규모 확장 불가 |
| ✅ **k6 스크립트 기반 부하 테스트** | 시나리오 재사용, VU/시간/Threshold를 코드로 관리, CI 연동 가능 | 스크립트 작성·유지 비용 |

**선택 이유**: 수동 확인은 "재현 불가능"과 "정량적 지표 없음"이 치명적이었다 — 개선했는지 아닌지조차 숫자로 증명할 수 없는 방식이라 애초에 후보가 되기 어려웠다.

**선택 및 적용**

- Smoke(VU 1, 30초) → Load(VU 20, 5분) → Stress(VU 최대 150~200) 3단계 부하 테스트 구성
- 게스트 로그인, 호가창 조회, WebSocket 연결을 각각 별도 시나리오로 분리
- 로컬/EC2 환경을 옵션 하나로 전환 가능하게 구성
- Threshold(응답시간, 실패율) 미달 시 k6가 실패 코드로 종료 → CI 실패 처리와 연동

**결과**

- 재사용 가능한 3단계 부하 테스트 체계 구축
- **테스트 준비 과정에서 Redis N+1 병목을 미리 인지** → [1번 항목](#1-호가창-실시간성-개선--rest-polling--websocket--dirty-flag--redis-pipeline) 개선 작업으로 연결

</details>

<details id="9-hpa-horizontal-pod-autoscaler" style="margin-bottom: 24px; border: 1px solid rgba(128,128,128,0.3); border-radius: 6px; padding: 12px;">
<summary><span style="font-size:1.2em; font-weight:700">9. 트래픽 변화에 서버를 어떻게 대응시킬 것인가 — 고정 Replica VS HPA 오토스케일링</span></summary>

**상황**

- Backend Replica 수가 고정되어 있음
- 트래픽 몰릴 때는 수동으로 늘려야 하고, 평상시에는 리소스 낭비

**검토한 대안**

| 방식 | 장점 | 단점 |
|---|---|---|
| Replica 수 고정 | 설정 단순, 예측 가능 | 트래픽 급증 시 수동 대응 필요, 평상시 리소스 낭비 |
| ✅ **HPA(Horizontal Pod Autoscaler) CPU 기반 오토스케일링** | 트래픽에 따라 자동으로 증감 | Pod에 CPU Request 정의 필요, Threshold 튜닝 필요 |

**선택 이유**: 실시간 시뮬레이션 서비스 특성상 트래픽이 몰리는 시점을 사람이 예측해서 미리 대응하기 어려웠다. 고정 Replica의 "수동 대응 필요"라는 단점이 운영 부담으로 직결되는 반면, HPA의 단점(CPU Request 설정, Threshold 튜닝)은 한 번만 세팅하면 되는 초기 비용이라 격차가 컸다.

**선택 및 적용**

- Backend Deployment에 HPA 적용: CPU 사용률 70% 기준, 최소 2 ~ 최대 5 Replica로 자동 조정
- HPA가 CPU 사용률을 계산하려면 Pod에 CPU Request 정의 필요 → Resource Request/Limit 함께 설정 (데이터팀에서 안내받은 baseline 값 반영)

**결과**

- **CPU 사용률 70% 초과 시 자동 증설, 트래픽 감소 시 자동 축소**
- 트래픽 급증 대응과 평상시 리소스 절약을 동시에 확보

</details>

<details id="10-멀티-pod-스케줄-중복-실행--shedlock-분산-락" style="margin-bottom: 24px; border: 1px solid rgba(128,128,128,0.3); border-radius: 6px; padding: 12px;">
<summary><span style="font-size:1.2em; font-weight:700">10. 멀티 Pod 환경에서 스케줄 중복 실행을 어떻게 막을 것인가 — ShedLock 분산 락</span></summary>

**상황**

- Backend를 HPA로 최소 2대 이상 운영
- 봇 주문 생성/매칭/게임 시간 진행 스케줄이 Pod마다 독립적으로 중복 실행
- 봇 주문 중복 생성, 게임 시간 이중 진행, 체결 중복 처리 위험 발생

**검토한 대안**

| 방식 | 장점 | 단점 |
|---|---|---|
| 서비스를 아이템별/역할별로 쪼개 각자 하나씩만 담당(MSA 분리) | 근본적인 구조적 해결 | 일정상 지금 단계에서 적용하기엔 범위가 큼 |
| ✅ **분산 락으로 특정 시점에 한 Pod만 실행되도록 제어** | 기존 구조를 크게 안 건드리고 빠르게 적용 가능 | 락 획득/해제에 약간의 오버헤드 발생 |

**선택 이유**: MSA 분리가 더 근본적인 해결책이긴 하지만, 남은 일정 안에 끝내기엔 범위가 너무 컸다. 분산 락은 오버헤드라는 단점이 있어도 기존 코드를 거의 안 건드리고 바로 적용 가능해서, 지금 시점엔 훨씬 현실적인 선택이었다.

**선택 및 적용**

- MSA 분리는 일정 제약으로 보류, 구조적 분리보다 스케줄 제어 우선 적용
- ShedLock 도입, Redis를 락 저장소로 사용
- 봇 주문 생성·매칭 처리·게임 시간 진행 스케줄에 각각 락 적용 → 여러 Pod 중 한 곳에서만 실행

**결과**

- **멀티 Pod 환경에서 봇 주문 중복 생성, 매칭 중복 처리, 게임 시간 이중 진행 문제 해결**
- 기존 스케줄 코드 구조를 거의 바꾸지 않고 애노테이션 추가만으로 적용

</details>

---

## 추가로 확인/보완하면 좋은 부분

- 1번: 개선 전/후 실제 응답 속도 실측치를 확보하면 더 설득력 있음
- 3번: RDB → AOF 전환 전/후 CPU·메모리 사용량 비교 자료
- 5번: Refresh Token 도입, 토큰 전달 방식(URL Query → 쿠키/헤더) 개선은 향후 과제로 남겨둠
- 6번: 배포 중 실제로 요청 유실이 없었는지 확인한 사례
- 7번: 복구한 커버리지 게이트가 실제 파이프라인에서 정상적으로 통과/차단하는지 한 번 실행해서 확인
- 8번: 실제 k6 실행 결과(응답 속도, 실패율) 기록
- 9번: CPU Request/Limit baseline을 실측 기반으로 재조정
