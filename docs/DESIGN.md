# PocketShell (코드명 pkshell) — 설계/계약 문서 (SSOT)

사양: `.omc/specs/deep-interview-pc-terminal-to-android.md` (AC-1~22). 이 문서는 구현 계약이다. 컴포넌트 간 인터페이스를 바꾸면 이 문서를 먼저 수정한다.

## 0. 저장소 구조
```
host/                      .NET 8 솔루션 (Pkshell.sln)
  src/Pkshell.Core/           세션/ConPTY/스크롤백/크기정책/인증/외부콘솔/프로토콜 (class lib, net8.0-windows)
  src/Pkshell/                단일 exe `psh.exe` (serve | list | new | attach | pair | devices | revoke | console-reader | console-info)
  tests/Pkshell.Tests/        xUnit 단위 테스트
qa/Pkshell.QA/                E2E QA 드라이버 (.NET 8 console) — 호스트를 실제로 띄워 AC 검증, 리포트 출력
android/                   Kotlin Android 앱 (Gradle, AGP), 모듈: app, terminal-emulator, terminal-view (Termux에서 vendoring, Apache-2.0)
docs/
```

## 1. 호스트 런타임
- 언어: C# / .NET 8 (`net8.0-windows`), ASP.NET Core Kestrel (minimal API + WebSockets).
- 데이터 디렉터리: `PKSHELL_HOME` 환경변수, 없으면 `%APPDATA%\PocketShell`. 구조:
  - `config.json` `{ "port": 7380 }`
  - `cert.pfx` 자체서명 인증서(최초 실행 시 생성, RSA 2048, CN=PocketShell, 10년). SHA-256 지문(DER, 소문자 hex, 구분자 없음)을 `cert.sha256`에 기록.
  - `local.token` 로컬 CLI용 토큰(최초 생성, 32바이트 base64url).
  - `devices.json` `[{id, name, tokenSha256, createdAt, revoked, lastSeenAt}]` (토큰 원문은 저장하지 않음). `lastSeenAt`(0.2.230+)은 메모리에서 갱신하고 5분마다, 서버 종료·업데이트 직전에만 기록. 없으면 "기록 없음"
  - `sessions/<id>/meta.json`, `sessions/<id>/output.vt` (원본 출력 바이트 append)
- 포트: 기본 7380, `--port` 또는 config로 변경. **HTTPS/WSS만** 제공.
- 바인딩: `127.0.0.1` + 사설 IPv4(10/8, 172.16/12, 192.168/16) + Tailscale CGNAT(100.64.0.0/10) 인터페이스 주소. `0.0.0.0` 바인딩 금지. `--bind <ip>` 반복 지정 시 그것만 사용(QA용).
- `psh serve` 는 포그라운드 실행(콘솔). 로그는 stdout + `logs/host.log`.

## 2. 인증
- 모든 `/api/*`(pair/claim 제외)와 `/ws/*`는 `Authorization: Bearer <token>` 필요. WebSocket은 헤더 대신 `?token=` 쿼리도 허용(하위 호환; Android 앱은 헤더만 사용 — URL에 토큰을 싣지 않음).
- 토큰 종류: (a) local.token — **루프백(127.0.0.1) 접속에서만** 유효, (b) 기기 토큰 — devices.json에 해시가 있고 revoked=false.
- 실패 시 HTTP 401. revoke 즉시 해당 기기의 열린 WS 연결도 종료(close code 4401).
- 페어링: 휴대폰은 PIN 방식만 사용(12.1절). QR 페어링은 제거됨.
  - code 모드(로컬 도구·QA 전용): `POST /api/pair/start` (local 토큰 필요, 본문 생략 또는 `mode`≠`"pin"`) → `{code, expiresAt}`. code: 일회용, 32바이트 base64url, 5분 만료.
  - `POST /api/pair/claim` (인증 없음) body `{code, deviceName}` → `{deviceId, token}`. 코드 재사용·만료 시 401.
- `GET /api/devices` — local 토큰과 페어링된 기기(0.2.230+). `DELETE /api/devices/{id}` (revoke) — local 토큰과 페어링된 기기(0.2.231+, 그 전에는 local 토큰만). 공유 게스트는 둘 다 403, 해지된 기기는 401.
  - 폰에 연 이유: 사용자 결정(2026-12-31). 잃어버린 폰을 PC 앞이 아니어도 바로 끊을 수 있게 함. 앱은 해제할 때마다 폰의 지문·PIN·패턴을 확인하고, 화면 잠금이 없는 폰에서는 해제하지 않음.
  - 감수한 점: **잠금 확인은 앱에서만 한다. 호스트는 기기 토큰만 보며 확인했는지 알 수 없다.** 토큰을 빼낸 사람은 잠금 확인 없이 다른 기기를 모두 해제할 수 있음(같은 토큰으로 이미 PC 셸을 쓸 수 있으므로 닿는 범위가 늘지는 않음). 해제된 기기는 PC에서 새 PIN으로 다시 등록.
  - 브라우저 클라이언트는 기기 잠금을 확인할 수 없어 403. 요청의 `Origin`/`Sec-Fetch-Site` 헤더로 구분(브라우저가 붙이며 페이지 스크립트가 지울 수 없음). 저장된 이름("Windows · Chrome")은 기기가 보낸 글자라 쓰지 않음. 브라우저에서 토큰을 꺼내 다른 도구로 보내는 것까지 막지는 못함. 데스크톱(Mac) 앱의 토큰은 폰과 구분되지 않으며 그 앱에는 해제 화면이 없음.
  - 누가 누구를 해제했는지 id와 이름을 host.log에 남김. 서로 동시에 해제하면 먼저 처리된 쪽만 성공.
  revoke는 그 기기의 WS(4401)와 대기 중인 `/api/events`(401)를 바로 끊는다.
- 클라이언트(Android/CLI)는 서버 인증서를 **fp 지문으로 핀닝**(CA 검증 대신 지문 일치 검사).

## 3. 세션 모델
```
Session { id: string(12 hex), kind: "host"|"external"|"history"|"recent",
          title, shell: "cmd"|"pwsh"|"powershell"|"bash"|"wsl"|<exe>, cwd,
          state: "running"|"exited", createdAt, lastActivity (ISO8601 UTC),
          cols, rows, clients: [{id, type:"android"|"cli"|"qa", cols, rows}],
          pid (external), resumedFrom (nullable) }
```
- `host`: 호스트가 ConPTY(`CreatePseudoConsole`)로 띄운 세션. 클라이언트가 0명이어도 셸 종료 전까지 유지(AC-1).
- `history`: state=exited인 host 세션. 목록에 `kind:"history"`로 나옴. meta는 디스크에 남아 재부팅 후에도 유지(AC-4/11). 최근 50개 보관.
- `external`: 앱 밖 콘솔. id = `ext-<pid>`.
- `recent`: 닫힌 external 콘솔(콘솔 창 단위 = pid + 프로세스 시작 시각, 열려 있는 동안은 창마다, 닫히면 폴더당 가장 최근 1개만 남김(같은 폴더가 다른 창에 열려 있으면 삭제), 최근 200개, `recent-externals.json`). id = `rec-<12 hex>`, state=exited.
  호스트가 10초마다 가벼운 프로세스 스냅샷(`ExternalConsoles.Peek`)으로, 그리고 `GET /api/sessions` 때마다 관찰한다.
  `POST /api/sessions/rec-…/resume` → 그 폴더·셸로 새 host 세션을 만들고 AI가 있었으면 `claude --continue` /
  `codex resume --last` 입력(Enter 포함) 후 항목 삭제. `DELETE`는 항목만 삭제.
- host 세션 셸 환경에서 CLAUDECODE / CLAUDE_CODE_* / CLAUDE_PID / CLAUDE_EFFORT / AI_AGENT 제거(호스트가 Claude Code 안에서 시작돼도 셸 안 claude가 child session으로 돌지 않게 — 그러면 대화 기록 저장이 꺼져 --continue 불가).
- host 세션에서 도는 AI CLI를 20초마다와 종료 시 meta.agent에 기록 → 업데이트·재시작으로 끝난 세션을 resume하면 `claude --continue` / `codex resume --last` 입력.
- 폰 '최근' 섹션 = history + recent, lastActivity 내림차순, 한 폴더(대소문자·끝 구분자 무시)는 화면에 한 번만(실행 중·외부에 열린 폴더는 제외, 같은 폴더는 가장 최근 1개), 제목이 `…\System32\cmd.exe`인 외부 콘솔·최근 기록은 숨김, 개수는 폰 메뉴 '최근 목록 개수'(기본 8, 0=숨김).
- 폰 터미널 상단: 연결 점(초록 = 연결됨) + 제목, 원래 크기로 맞춤 버튼, 프로젝트 파일(폴더) 버튼 + ⋮ 메뉴(정보: 전체 제목·연결 상태·크기 / 보기 설정(글꼴·스크롤: 글꼴, 크기, 스크롤 감도 50~300% = 드래그 거리·튕김 속도 배율)). 보기 설정은 목록 메뉴에도 있다. 튕김: 진행 중인 튕김을 새 터치가 멈추면 그 속도를 0.6초 동안 기억해 같은 방향 튕김에 더함(최대 시스템 최대 속도의 4배). host 세션 기록도 픽셀 물리(Scroller)로 튕기고 줄 단위로 이동, 대체 화면(less·vim)은 튕김 없음. 연결이 아닐 때(연결 중·끊김·재연결)는 제목 아래 한 줄로 상태 문구를 보여 색에만 의존하지 않고, 점의 설명(TalkBack)도 상태 문구.
- 내 질문(0.2.226+): 세션 = ⋮ 맨 위 줄(0.2.245+, 전에는 상단 시계 아이콘), 챗 = 상단 시계 아이콘 → `QuestionsDialog`(세션·챗 공용 화면, 데이터는 따로: 세션 = `/questions`, 챗 = 이미 받은 그 챗의 메시지). AI가 실행 중인 세션에서만 보이고 게스트·관리자 세션은 없음. 로컬창 주소 기록(지구본)은 모든 세션의 상단 바에 있음. 상단 순서: 음성 · 이미지 · (맞춤) · 키보드 · 지구본 · 폴더 · ⋮. 누르면 채팅 보기의 그 메시지로 이동(`ChatPane.goTo`: 받은 범위 밖이면 그 자리부터 읽고 위·아래로 스크롤할 때 이어 읽음). 다시 입력은 채팅 보기의 입력칸에만 넣고 보내지 않음. 챗 모드의 챗 폴더 아이콘은 ⋮로 감.
- 오류 문구: "무엇이 실패 + 어떻게 복구" + 원인 한 줄(`ErrorText`). 파괴적 확인은 제목에 대상 이름, 버튼은 동사(종료하고 삭제 / 삭제 / 페어링 해제). 키 바 키캡은 TalkBack에 버튼 역할 + 읽을 이름(Page Up 등).
  글꼴 크기 6~32sp(기본 12). 핀치 = 그림 확대(`ZoomPanLayout`, 1~5배, 격자·PC 폭 그대로). 0.2.80~0.2.88은 핀치가 글꼴 크기를 바꿨으나 0.2.89에 사용자 요청으로 되돌림. 글꼴 크기(보기 설정)를 바꾸면 바로 다시 맞춰 폰 격자와 PC 세션 폭이 따라감(외부 콘솔은 다시 배치). 원래 크기 버튼 = 1배.
  외부 콘솔: PC 창 크기를 따라가지 않는다 — 폰은 설정 글꼴 크기의 폰 격자로 그리고, PC 각 행을 폰 폭에 맞게 다시 배치한다(`core/Reflow`: 폭을 넘는 행은 먼저 가장 긴 채움 문자 연속(공백·─ 등)을 줄여 구분선·상자를 폰 폭에 맞추고, 그래도 넘치면 줄바꿈, 색 유지, 커서 위치 매핑). PC 창은 그대로. PC 한 행이 폰 몇 줄 + 몇 글자로 넘쳐 몇 글자만 다음 줄로 밀리는 경우를 막으려고, 글꼴을 최대 1.25배 열까지 살짝 줄여 PC 폭이 폰 폭의 정수배가 되게 맞춘다(`Reflow.fitCols`, 2줄 이상이면 넓은 글자 경계용 +1열). 반대로 PC 창이 폰보다 좁으면(예: PC 48열, 폰 63열) 글꼴을 최대 1.35배(`Reflow.MAX_GROW`, 0.2.87+; 0.2.78~0.2.86은 1.6배)까지 키워 폰 열 수를 PC 열 수에 맞춘다. 그보다 작은 글꼴(보기 설정에서 줄임)이면 글꼴을 그대로 두고 폰 열 수로 다시 배치(문단 이어 붙인 뒤 폰 폭으로 접기)해 화면 일부만 쓰지 않게 한다. PC 프로그램이 PC 폭에서 스스로 접은 행(Claude Code diff의 `+` 연속 행, 표)은 다시 이을 수 없어 폰 오른쪽이 비던 문제. Claude Code diff는 0.2.90+에서 이어 붙임(`Reflow.diffContinues`/`layoutDiff`): 줄 번호 행(`  59 +`, 부호 = +/-/공백) 뒤에 번호 없이 같은 부호 열의 `+`/`-` 행 또는 글자 열에서 시작하는 행 = Claude가 고정 폭(PC 48열이면 41칸)에서 글자 단위로 자른 같은 줄. 자른 그대로 붙이고(다른 행보다 짧게 끝난 행 뒤에만 공백, 1칸 짧고 다음이 넓은 글자면 앞 글자가 좁은 글자일 때만 공백 — 한글 단어 중간이 더 많아서), 폰 폭에서 글자 열 아래로 다시 접음. 번호 행이 기록에서 사라진 경우(Claude 화면 다시 그리기)는 같은 들여쓰기·같은 부호로 같은 폭에서 잘린 행 묶음(`headlessDiff`, 들여쓰기 4칸 이상, 마지막 빼고 최장 폭 −2 이상)만 이어 붙임. 코드 줄의 들여쓰기에서는 줄을 끊지 않음. 한계: 한글 단어 사이 공백이 가끔 빠짐(잘린 자리가 공백인지 넓은 글자가 안 들어간 것인지 폭으로 구분 불가). PC 프로그램(Claude Code 등)이 PC 폭에서 단어 단위로 접은 문단은 다시 한 줄로 이어 붙인 뒤 폰 폭으로 접는다(`Reflow.joins`: 앞 행이 PC 폭의 3/4 이상이고 다음 행 첫 단어가 앞 행 뒤에 안 들어갔을 폭, 상자·구분선·새 목록 항목(- ● ⎿ 1.)·들여쓰기 감소는 제외, 긴 토큰(경로·URL)은 공백 없이 이음). 폰 줄바꿈은 단어 경계 우선, 이어지는 줄은 매달린 들여쓰기(목록 기호 뒤 글자 열 또는 PC 연속 들여쓰기). 기록 스크롤 단위 = 폰 줄. 확대는 핀치로만, 원래 크기 버튼 = 1배. 화면: 어두운 그래파이트 테마(values/colors.xml 토큰, 강조색 1개), 세션 카드에 상태 점(실행 중 초록)과 최근 활동 시간(외부 콘솔 = 제목·폴더·화면이 마지막으로 바뀐 때, ConsoleActivity), 키바는 키캡 모양. 태블릿·가로(`ui/WideScreen`): 세션 목록은 화면 폭 360dp마다 1열(최대 3열, 섹션 제목은 전체 폭), 페어링 폼은 최대 560dp·파일 목록은 최대 840dp로 가운데 정렬, 터미널은 화면을 채우고 키바는 키가 화면보다 좁으면 가운데 정렬.
  글꼴 = 시스템 monospace / D2Coding / JetBrains Mono(번들, OFL — `assets/licenses`). 외부 콘솔도 이 크기 그대로(폰 폭에 맞춰 줄바꿈).
- 프로젝트 파일(호스트 ≥ 0.2.20): 시작 폴더 = `GET /api/sessions/{id}`의 현재 cwd, 그 위로는 올라가지 않는다(폰 UI 제한).
  탐색기: 경로 이동 바(상위 폴더로 바로 이동), 이름 검색, 정렬(이름/최근 수정/크기, 폴더 먼저, 기억), 종류별 아이콘, 상대 시간, 폴더·파일 개수, 길게 누르면 작업 시트(보기/다운로드/열기/PC 경로·이름 복사). 뷰어: 줄 번호, 터미널 글꼴, 이미지 핀치 확대, 이미지 ◀ ▶·좌우 스와이프(1x일 때만)로 같은 폴더 이미지 이동(탐색기 정렬 순서, 끝에서 멈춤, `n / N` 표시). 음악(0.2.221+, `AudioFiles`, `AudioPlayerActivity`): 동영상처럼 `GET /api/files/content`를 Range로 스트리밍(Media3 1.5.1), 같은 폴더 음악을 탐색기 정렬 순서로 이전/다음·이어 재생. **화면에 보이는 동안만 재생**(0.2.222+, 사용자 결정): 플레이어는 onStart~onStop에만 있어 전원 버튼·홈·다른 앱·닫기에서 소리와 연결이 끝나고, 돌아오면 같은 위치에서 멈춘 채 ▶를 기다림. 서비스·미디어 알림 없음. 재생 중에는 `keepScreenOn`으로 화면 자동 꺼짐을 막고 멈추면 풂. 요청마다 PC 주소를 다시 정함(항목 주소는 `https://pc.invalid/?path=`, `Call.Factory`에서 실제 주소·토큰으로 바꿈). 오디오 포커스(동영상 보기도 요청)·이어폰 분리 시 일시정지. 재생 못 하는 형식(wma·aiff·ape 등, ALAC처럼 디코더가 없는 것)은 안내 + 다른 앱으로 열기, 이전/다음 목록에서는 확장자로 빼고 이어 재생 중 만나면 건너뜀. 터미널 링크 한 번 누르기: 링크 위를 정확히 누르면 길게 누르기 메뉴의 첫 항목 실행(파일·이미지/문서 웹 주소는 뷰어, `:줄`은 원문 보기로 그 줄까지 스크롤, 그 밖의 웹 주소는 로컬창), 터미널로는 전달 안 함(마우스 모드 클릭 포함), 플링 중 누름은 링크 안 엶. 터미널 링크 길게 누르기: 열기 / 복사(파일은 전체 경로). 파일 경로와 이미지/문서 웹 주소는 앱 뷰어(웹 주소는 로컬창 프록시로 받아 옴), 그 밖의 웹 주소는 로컬창(`LinkTargets`).
  앱 안 문서 보기(hwp·hwpx 0.2.212+, docx·xlsx·xlsm·xls·pptx 0.2.213+): `OpenRoute.DOCUMENT` → `ExternalOpen.download`(cache/open) → `DocViewerActivity`(보기 전용). 종류별 폴더(`ExternalDocs.viewer`: `assets/hwp`·`word`·`excel`·`slides`) + 공용 `assets/common`. WebView는 그 폴더의 번들 파일과 문서 하나만 받음(`shouldInterceptRequest` 허용 목록, 나머지 403, `blockNetworkLoads`, CSP, JS 브리지 없음 — 상태는 페이지 제목 `doc:page:n:전체`·`doc:ready`·`doc:error:locked|broken`으로 전달). 글꼴은 폰 시스템 글꼴로 대체, Symbol/Wingdings 글머리 기호는 `common/symbols.js`가 일반 유니코드로 바꿈. 라이브러리 원본·버전·체크섬·고지 = `assets/licenses/*`.
  탐색기 닫기와 마지막 폴더(0.2.228+): 맨 위 ←는 어느 폴더에서든 닫기(선택 중이면 선택 끝내기, 찾기 중이면 찾기 닫기), 폰의 뒤로는 지나온 폴더 → 위 폴더 → 닫기. 세션에서 연 탐색기(`sessionIntent`, 키 = PC/세션, PC 콘솔은 번호가 재사용되므로 폴더까지)와 PC 탐색기(`pcBrowserIntent`, 키 = PC)는 마지막 폴더와 스크롤 위치를 폰에 저장(`FolderPlacesStore`, 200개까지, 목록이 실제로 열린 폴더만). 셸이 다른 폴더로 옮겨 갔으면 전에 보던 최상위 폴더 기준으로 열고 ⋮ "세션 폴더로 이동"이 지금 폴더로 감. 기억한 폴더가 400/403/404면 위로 올라가며 열리는 곳을 보여 주고 토스트 한 번. 연결 실패는 그대로 두고 다시 시도. 폴더를 지정해 여는 곳(폴더 경로 누르기, 챗 폴더)과 고르기 모드(예약 작업 폴더, 챗 첨부)는 기억을 쓰지도 바꾸지도 않음.
  HTML 보기(html·htm, 0.2.214+): `OpenRoute.HTML` → `HtmlViewerActivity`(줄 번호가 있으면 원문 `FileViewerActivity`). 가짜 주소 `https://pocketshell-page.invalid/` 아래로 PC 폴더를 보여 줌, 규칙은 모두 `core/HtmlPage`. `/` = 페이지 폴더에서 최대 2단계 위(드라이브·공유 루트, `C:\Users`, 사용자 폴더까지는 안 올라감). 앱이 `ApiClient.download`로 받아 `shouldInterceptRequest`로 넘김(토큰은 페이지에 안 보임, GET만, 페이지 자원 확장자만 — json·env·txt 등은 PC에 요청하지 않음, 파일당 50MB). **스크립트는 PC 파일을 보여 줄 수만 있고 읽을 수 없음**: CSP `sandbox`에 `allow-same-origin`이 없어 출처가 `null` → fetch/XHR·canvas·cssRules·iframe 읽기를 브라우저가 거부(글꼴만 CORS 허용). 예외는 데이터 파일(0.2.215+, `HtmlPage.mayRead`): json·geojson·jsonl·ndjson·csv·tsv, **처음 누른** HTML의 폴더와 하위 폴더만(링크로 옮겨도 기준 그대로, 드라이브 루트·사용자 폴더·바탕 화면·문서·다운로드 등은 같은 폴더만), GET/HEAD, 점으로 시작하는 이름·node_modules·비밀 정보를 뜻하는 이름·8.3 짧은 이름 거부, 허용한 응답에만 `Access-Control-Allow-Origin: null`. 데이터를 한 번 읽으면 화면을 닫을 때까지 외부 요청은 `CDN` 목록만 허용(빼돌리기 줄이기, 완전 차단은 아님: 누른 링크·미리 열어 둔 연결·외부 iframe의 WebSocket·WebRTC). 정션·심볼릭 링크는 호스트가 알려 주지 않아 구분 못 함. `allow-same-origin`을 넣거나 다른 종류에 CORS를 열면 이 규칙이 깨짐. localStorage·쿠키는 페이지를 떠나면 사라지는 메모리 대체품. JS 브리지 없음, 로컬창과 다른 WebView 프로필, 화면이 뒤로 가면 요청 거부(로컬창 프록시를 못 쓰게), 닫을 때 렌더러 종료(멈춘 스크립트가 다음 페이지까지 멈추게 함).
  hwp = rhwp(WASM, 쪽마다 SVG `<img>`, 화면 근처 쪽만 유지). word = docx-preview + JSZip(실제 쪽 수를 알 수 없어 쪽 표시 없음, EMF·WMF 그림은 안내 글자). excel = SheetJS를 Web Worker에서 실행, 화면에 보이는 칸만 그림, 시트당 100,000행까지, 틀 고정·병합·표시 형식·저장된 수식 값, 서식은 `excel/sheet.js`가 styles.xml에서 직접 읽음(xls는 채우기 색만), 차트·그림은 안내 문구만. slides = @aiden0z/pptx-renderer, 화면 근처 슬라이드만 그림. doc·ppt·odf·rtf는 폰의 다른 앱(`OpenRoute.EXTERNAL`): doc 라이브러리는 목록 기호·머리글이 빠지고 ppt 라이브러리는 소스가 비공개라 넣지 않음. 표 계산 순수 함수 테스트: `node --test android/app/src/test/js/sheet.test.js`.
  - `GET /api/files?path=<절대경로>` → `{path, entries:[{name, dir, size, modified}]}` (폴더 먼저, 이름순)
  - `GET /api/drives` (0.2.73+) → `{places:[{name, path, kind:"folder"|"drive"}]}`: 사용자 폴더·바탕 화면·문서·다운로드·트레이 프로젝트 폴더(없는 폴더·중복 제외), 그 뒤 준비된 드라이브(CD 제외). 폰 세션 목록의 **PC 탐색기**가 "내 PC"로 시작해 어디든 탐색, 폴더에서 "여기서 열기" → 터미널 / 감지된 AI CLI → `POST /api/sessions {cwd, title=폴더 이름, agent?}`.
  - `GET /api/files/search?path=&q=` (0.2.202+) → `{path, hits:[{name, folder(상대), size, modified}], more, timedOut}`. 하위 폴더 전체, 이름 부분 일치(대소문자 무시)·`.png`=확장자·`*`/`?` 와일드카드. .git·node_modules·bin·obj 등과 숨김·시스템·링크 폴더 제외, 500개·10초 상한, 요청 취소 시 중단. 게스트 불가(ShareAccess 목록 밖). 폰 탐색기 찾기: 400 ms 뒤 요청, 새 검색어면 이전 요청 취소, 그동안·실패 시 이 폴더만 거름. 결과는 이름 + 상대 폴더, 누르면 공용 열기, 길게 누르면 "폴더로 이동".
  - `GET /api/files/content?path=` → 파일 바이트(range 지원). 폰: 텍스트(≤2MB, UTF-8→CP949) / 이미지 미리보기, 다운로드는 SAF CreateDocument.
  - `PUT /api/files/content?path=&expected=<sha256>[&force=1]` (0.2.196+, 본문 = 저장할 바이트 그대로): 폰 파일 보기의 텍스트 편집 저장. 경로 규칙은 읽기/업로드와 같은 `ProjectFiles.Normalize`(절대 경로). 있는 파일만(폴더·없는 파일은 404, 새로 만들지 않음), 본문·기존 파일 모두 ≤1MB(413), 본문은 엄격한 UTF-8이어야 함(400). `expected`(폰이 불러온 바이트의 SHA-256)가 지금 파일과 다르면 409 `{error, code:"changed", sha256:<지금 값>}`, 아무것도 쓰지 않음. `force=1`이면 비교 없이 덮어씀(폰이 확인을 받은 뒤에만). 쓰기는 같은 폴더의 임시 파일(`.<이름>.<guid>.pkedit`)에 쓰고 flush 후 `File.Replace`(속성·ACL 유지)로 교체, 실패하면 원본 그대로 + 임시 파일 삭제. 읽기 전용 파일은 403. 응답 `{path, sha256, size, modified}`. host.log에 `files: edited …`. 공유 게스트는 403(`ShareAccess`에 없음). 폰: UTF-8(BOM 유무 그대로)·줄바꿈(CRLF/LF, 섞이면 많은 쪽) 유지, 바이너리·UTF-8 아님·1MB 초과는 편집 막음, 409면 다시 불러오기(편집 버림) / 내 텍스트 복사 / 덮어쓰기(확인 후) 선택, 저장 안 한 채 뒤로 가면 확인. 저장 응답을 못 받았을 때(once) 다시 저장해 409가 오고 그 sha256이 보낸 바이트와 같으면 저장된 것으로 본다.
  - `POST /api/files/upload?dir=&name=[&overwrite=1]` (본문 = 파일, ≤1GB, 임시파일 후 이동) → 있으면 409.
  - `POST /api/files/run` (0.2.235+) body `{path, cols?, rows?}` → 세션 JSON. `.bat`/`.cmd`를 그 폴더의 새 PowerShell 세션에서 실행하고 프롬프트를 남김(제목 = 파일 이름). 검사(`BatchRun.Check`): `ProjectFiles.Normalize`, 확장자, 존재, `\\?\`·대체 스트림 거절 → 400/404. 경로는 명령 글에 넣지 않음: 따옴표로 감싼 경로를 환경 변수 `PKSHELL_RUN_FILE`에 담고 명령은 고정 `cmd.exe /v:off /c %PKSHELL_RUN_FILE%`(cmd는 변수를 한 번만 펼치고, 파일 이름에는 `"`가 없어 `& ^ % ! ( )`가 글자로 남음. PowerShell의 `& 'x%OS%.bat'`는 다른 파일을 실행함). UNC 폴더는 cmd가 작업 폴더로 쓰지 못해 Windows 폴더에서 실행(탐색기 더블클릭과 같음). 별도 경로라 이전 PC는 빈 404. 게스트 403. 폰(`BatchRunner`): 탐색기에서 누르면 바로 실행(고르기·선택 모드 제외), 글 속 경로는 메뉴(`PcLinks.batchMenu`), `RunGate`로 두 번 누름 방지, 요청은 다시 보내지 않음(`once`).
  - `POST /api/files/op` (0.2.76+) body `{op, paths?, dest?, name?}` → `{done, paths, errors}`: `copy`/`move`는 paths를 dest 폴더로(같은 이름이 있으면 Explorer식 새 이름 "a - 복사본.txt"·"a (2).txt", 덮어쓰기 없음, 폴더를 자기 안으로는 거절, 다른 드라이브 폴더 이동은 복사 후 삭제, 정션은 건너뜀), `delete`는 휴지통(`RecycleBin.Send`), `rename`은 paths[0]을 name으로(있으면 409, 대소문자만 바꾸기 가능), `mkdir`은 dest에 name(없으면 "새 폴더", 겹치면 "새 폴더 (2)"). 항목별 실패는 errors에. 압축·압축 풀기는 18절. 폰은 길게 눌러 선택 모드, 복사·잘라내기는 앱 안 클립보드(같은 PC만)에 두고 다른 폴더에서 붙여넣기.
- 웹 보기(0.2.81+): PC가 닿는 웹(회사 내부망, PC 자신의 localhost)을 폰 앱 안에서 연다.
  - 호스트 `wss://…/ws/tunnel?host=H&port=P`: 기기 토큰 인증(다른 API와 같음), PC에서 H:P로 TCP 연결 후 바이트를 그대로 이진 메시지로 중계. 연결 실패는 업그레이드 전에 502 + 이유. 열림·닫힘(주고받은 바이트)을 host.log에 남김. 페어링한 기기는 이미 PC 셸이 있으므로 새 권한은 아님.
  - 주소 표시(0.2.223+): 찾기는 모두 `TerminalLinks.web`(줄 단위, 한글 조사·짝 안 맞는 괄호·문장 부호 제외). 터미널은 **그릴 때만** 칠함(`TerminalLinkRanges` → `TerminalRenderer`, 배경 밝기에 따라 두 파랑 + 밑줄, 커서 칸 제외). PC로 오가는 데이터와 화면 버퍼는 그대로. 칠할 칸은 `ScreenLinks`(순수 함수)가 찾음: 터미널 줄바꿈, 프로그램이 직접 끊은 줄(오른쪽 끝 4칸 안에서 끝나고 다음 줄이 주소 조각으로 보일 때만), 표 칸. 누르기도 같은 결과를 써서 파란 칸 = 열리는 칸. `TerminalLinkMarker`가 화면 글이 바뀔 때만 다시 찾고 최근 400줄의 결과를 기억(스크롤마다 정규식을 돌리면 프레임이 10 → 40 ms, 기억하면 13~16 ms: 줄마다 주소 2개, 디버그 빌드). 나머지 화면은 `WebLinks`(색, 한 번 누르기, 길게 누르기 = 열기/복사). 주소 3000개가 넘는 글은 보이는 줄 근처만 표시.
  - 파일 경로 표시(0.2.227+): 같은 화면·같은 방식(`TerminalLinks.all` = 주소 + `PathLinks`). 절대 경로(`C:\`, `C:/`, `/c/`, `file:///`, UNC)와 확장자를 아는 상대 경로. 알려진 확장자에서 이름이 끝나고(뒤의 한글·괄호 제외), 따옴표·백틱 안은 공백 포함. 리눅스 경로·도메인·셸 프롬프트(`C:\x>`)는 제외. 프로그램이 끊은 줄은 `ScreenLinks.pathGoesOn`: 앞줄이 오른쪽 끝까지 차 있고 이어 붙인 조각에 폴더 구분이나 아는 확장자가 있을 때(끝에 자리가 남았으면 공백에서 접힌 것으로 봄). 상대 경로는 한 줄에 못 들어갈 길이일 때만. 글로 정할 수 없는 나머지 해석은 `Link.others`에 담아, **누를 때만** 각 후보의 폴더를 `GET /api/files`로 읽어 실제로 있는 가장 긴 경로를 엶(`PcLinks.find`). 그리는 동안에는 PC에 묻지 않음, 새 API 없음(접근 규칙·게스트 제한 그대로). 상대 경로 기준: 세션 폴더(물어볼 때마다 현재 값) / 챗 폴더 / 미리보기는 그 파일의 폴더부터 위로 5단계. 거기에 없으면(0.2.246+, `LinkLookup.locate`) ① 링크보다 위에 적힌 경로의 폴더(`Link.near`, 가까운 것부터 5개, 터미널은 300줄·글 화면은 2만 자까지, 3초 제한) ② 첫 기준 폴더 아래를 기존 `GET /api/files/search`로 이름 검색(폴더가 함께 적힌 링크는 경로 끝이 같은 것만). 여러 개이거나 검색이 시간·개수 제한에 걸리면 목록에서 고름. 이름만 적힌 파일이 기준 폴더와 바로 위에 적힌 폴더에 둘 다 있어도 고름. 위에 적힌 네트워크 공유는 세션이 같은 공유에 있을 때만 봄(글만으로 PC가 다른 서버에 로그인하지 않게). 게스트에게는 경로를 표시하지 않음. 마크다운은 그리기 전에 경로 속 `\`·`_`를 이스케이프(`protectMarkdown`). 스크롤 프레임 중간값(릴리스 빌드, 줄마다 경로 2개) 9 → 10 ms, 연속 출력 12 → 15 ms.
  - 폰 `WebActivity`: `androidx.webkit.ProxyController`로 앱 WebView의 모든 요청을 `LocalWebProxy`(127.0.0.1 임의 포트, 화면이 열려 있을 때만)로 보냄. `removeImplicitRules`라 localhost도 PC의 localhost. 프록시는 CONNECT(https·wss)는 터널, 평문 HTTP는 요청 줄을 원본 형식으로 바꾸고 `Connection: close`로 한 터널 한 요청(`core/ProxyHead`). 링크·쿠키·TLS는 WebView와 사이트 사이에서 그대로 동작(주소 재작성 없음).
  - 루프백 포트는 다른 앱도 닿을 수 있어, 실행마다 임의 Basic 비밀번호를 요구(없으면 407). WebView는 `onReceivedHttpAuthRequest`(realm "PocketShell")에서 그 값으로 응답. 사이트 자체 로그인(Basic 등)은 입력 창, 인증서 오류는 경고 후 사용자가 계속/취소.
  - 주소창(스킴 없으면 http://), 뒤로·앞으로·새로고침, 즐겨찾기(⋮ > 추가, 목록에서 길게 눌러 삭제), 마지막 주소 기억. 다운로드는 미지원.
  - 한계: PC가 꺼져 있거나 호스트가 안 돌면 안 열림. 사내 보안 정책 확인은 사용자 몫.
- PC 화면(`Pkshell.Core/Screen/`, 폰 `ScreenActivity`): PC 바탕 화면을 실시간으로 본다. 크롬 원격 데스크톱처럼 터치·키보드로 PC를 조작(아래 "원격 조작", 손동작은 19절).
  - 호스트 `wss://…/ws/screen?max=1920&fps=30[&monitor=0&kbps=3000]`: 기기 토큰 인증, 공유 게스트는 403(ShareAccess). 잠긴 PC는 업그레이드 전에 423 `{error, code:"pc_locked"}`(클립보드와 같은 `ClipboardImage.IsSessionLocked`).
  - 이진 메시지 = H.264 Annex-B 접근 단위 1개 + 16바이트 빅엔디언 헤더: 버전(1) u8, 플래그 u8(1=키 프레임, 2=SPS/PPS 포함), 폭 u16, 높이 u16, 예약 u16, 캡처 시각 µs i64. 키 프레임은 항상 SPS/PPS를 앞에 붙임(`AnnexB.WithParameterSets`). 텍스트 = JSON 제어: 호스트 → `{"type":"hello",encoder:"hw"|"sw",name,width,height,fps,monitor(장치 이름),index,monitors:[{index,name,x,y,width,height,primary,rotation}]}`(모니터 사각형 = 물리 픽셀, 회전 적용), `{"type":"state",state:"live"|"locked"|"screensaver"|"paused"|"error",message}`, `{"type":"cursor",x,y,visible}`(마우스 포인터, 스트림 모니터의 0..1, 바뀔 때만 최대 20Hz, 다른 모니터·숨김이면 visible false), 원격 조작 메시지(아래). 폰 → `{"type":"keyframe"}`, `{"type":"monitor","index":n}`(모니터 전환), 원격 조작 메시지.
  - 모니터 전환: 번호 = 주 모니터 먼저, 그다음 어댑터·출력 순서(`DesktopCapture.FindOutput`). `monitor` 메시지는 누군가 조작 중이면 그 기기만 보낼 수 있고(아니면 무시), 끌기 중인 버튼을 먼저 뗀 뒤 공유 스트림의 옵션을 바꿔 파이프라인을 다시 만들고 새 hello를 보냄(같은 스트림을 보는 다른 폰도 함께 바뀜, 새 시청자의 `monitor=` 질의와 같은 규칙). 폰은 모니터가 2개 이상일 때만 상단 `모니터` 버튼(선택 대화상자), 다시 연결할 때 `&monitor=n`으로 같은 모니터를 요청.
  - 지연 생성: 첫 시청자가 붙을 때 작업 스레드 1개가 D3D11 장치·DXGI 데스크톱 복제·비디오 프로세서(BGRA→NV12, 긴 변 ≤ max로 축소, BT.709 제한 범위)·MF H.264 인코더를 만들고, 마지막 시청자가 나가면 모두 해제(MFShutdown 포함). 대기 중에는 아무것도 없음.
  - 인코더: 하드웨어 MFT(비동기, MF DXGI 장치 관리자로 텍스처 입력) 우선, 안 되면 Microsoft 소프트웨어 H.264 MFT(동기, 스테이징 복사). 저지연·CBR·High·B 프레임 없음(POC 2, 순서 바꿈 0이라 폰이 프레임마다 바로 표시), 시청자 합류·요청 시 강제 키 프레임(ICodecAPI). 화면이 바뀌면 바로, 바뀐 것이 없으면 선명해질 때까지만 보냄. 응답하는 폰(0.2.243+)은 연결에 맞춘 비트레이트·최대 60fps(19.7), 옛 폰은 고정 3Mbps·30fps·키 프레임 4초·정지 화면 1초마다.
  - 시청자별 큐(최대 3프레임): 가득 차면 델타 프레임을 버리고 다음 키 프레임까지 델타는 모두 버린 뒤 키 프레임 요청. 새 시청자도 키 프레임부터.
  - 정지 화면은 복제가 프레임을 안 줘서 첫 그림은 GDI(BitBlt)로 한 번 읽음. 모니터 절전 중에는 DWM이 합성을 멈춰 복제·GDI 모두 옛 그림이라, 시작할 때와 30초마다 `SetThreadExecutionState(ES_DISPLAY_REQUIRED)`로 디스플레이를 켬(끝나면 평소대로 꺼짐).
  - ACCESS_LOST(해상도 변경·전체 화면 전환)는 바로 다시 만들고, 연속 실패(잠금·UAC·화면 보호기 = 보안/별도 데스크톱)면 state 알림 후 0.1초→최대 2초 간격으로 재시도. 로그: 시작(모니터·크기·인코더 hw/sw)·정지·HRESULT 오류.
  - 폰: 세션 목록 ⋮ > PC 화면. TextureView + MediaCodec("video/avc", csd-0/1, API 30+ KEY_LOW_LATENCY), 크기가 바뀌면 키 프레임에서 다시 설정. 폰 쪽 큐도 같은 키 프레임 규칙(`FrameDropQueue`). 핀치 확대·끌기(`RemoteViewport`), 가로 회전, 화면 켜짐 유지. onPause에서 소켓을 닫아 PC 캡처가 멈춤. 423이면 잠금 안내 대화상자, 실패·끊김이면 다시 연결 버튼.
  - 마우스 포인터: 영상에는 없음. 캡처 스레드(모니터별 DPI 인식)가 `GetCursorInfo`를 50ms마다 읽어 바뀌면 `cursor` 메시지, 폰이 화살표(`ic_cursor`)를 확대·이동에 맞춰 그림. 모양은 시스템 포인터의 핸들과 비교해 `shape`로 보냄(text, hand, ew, ns, nwse, nesw; 그 밖은 화살표).
  - 화면 보호기(0.2.239+, `Screen/ScreenSaver.cs`): 보호기는 따로 있는 `Screen-saver` 데스크톱에서 돌아 복제도 입력도 안 됨. 마이크로소프트 KB 140723 방식으로 그 데스크톱을 읽기·쓰기 권한만으로 열고(`OpenDesktop`) 보이는 창 중 프로그램이 `.scr`인 것에만 `WM_CLOSE`. 그 데스크톱이 없으면 지금 데스크톱의 `.scr` 창. 암호를 묻는 보호기(`SPI_GETSCREENSAVESECURE` 또는 정책)는 건드리지 않고 `locked` 상태. 사용자의 보호기 설정은 바꾸지 않음. 단계마다 `screen saver:` 로그.
    - 끄는 때: 원격 조작을 시작할 때, 조작 중에 오는 마우스·키·글(보호기를 끄는 데만 쓰고 PC에는 전달하지 않음, 끝난 뒤 0.4초까지), 폰의 `{"type":"saver"}`(보기만 할 때의 단추). 권한 = 페어링된 기기 + `remoteControl` 허용 + 다른 기기가 조작 중이 아님 + 잠기지 않음. 호스트 기능 이름 `saver`, 없으면 폰은 옛 안내문.
    - 보는 동안: 작업 스레드가 `SetThreadExecutionState(ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED)`를 처음부터 끝까지 유지(그림이 없거나 파이프라인을 다시 만드는 동안도), 나가면 해제. 문서에 이 함수는 화면 보호기를 막지 않는다고 되어 있어, 그래도 시작되면 위 방법으로 끔.
- PC 화면 원격 조작(0.2.188+, `Screen/RemoteInput.cs` `RemoteControl`, `Screen/Win32InputSink.cs`, `Server/ScreenFocus.cs`, 폰 `core/RemoteControl.kt`):
  - 허용: config.json `remoteControl`(기본 true). 페어링된 기기만(공유 게스트는 `/ws/screen` 자체가 403), 한 번에 한 기기만 조작. 폰 → `{"type":"control","on":true|false}`, 호스트 → `{"type":"control",allowed,active,message,code}`(접속 직후와 요청마다; code = busy "다른 기기가 조작 중" / disabled "PC 설정에서 원격 조작이 꺼져 있음" / ended: PC에서 끊음·기기 등록 취소·같은 기기의 새 연결로 넘어감). 같은 기기(기기 ID)가 새 연결로 다시 요청하면(옛 연결이 반쯤 열린 채 남은 경우) 새 연결이 이어받음(옛 연결의 눌린 버튼은 뗌). 기기 해지(`DELETE /api/devices/{id}`)는 소켓을 닫기 전에 조작부터 끝내고, 입력 메시지마다 기기가 아직 등록돼 있는지도 확인. allowed false면 폰은 `조작` 버튼을 숨김. 화면을 열면 연결마다 한 번 조작을 요청(0.2.238+, `보기만 하기`면 안 함). 거절되거나 PC에서 끊으면 `조작 켜기`를 눌러야 다시 요청.
  - 입력 메시지(조작 중인 기기 것만, 나머지는 무시): `{"type":"mouse","action":"move|down|up|click|wheel",x,y(스트림 모니터의 0..1),monitor(마지막 hello의 index, 다르면 버림),button:"left|right|middle",count(1..3),dx,dy(WHEEL_DELTA 단위, ±2400으로 자름; dy>0 = 위로)}`, `{"type":"key",vk,mods:["ctrl","alt","shift","win"]}`(완결된 한 번 누름: 수정 키 누름→키 누름·뗌→수정 키 뗌, 키를 누른 채 두는 메시지는 없음), `{"type":"text",text}`(최대 500자, UTF-16 단위마다 `KEYEVENTF_UNICODE` 누름·뗌 → PC의 IME·자판 상태와 무관, 줄바꿈 = Enter(CRLF는 1번), 탭 = Tab, 다른 제어 문자는 버림). VK는 0x08..0xFE, VK_SLEEP(0x5F) 제외. 글자 500자는 서로게이트 쌍을 자르지 않음. 숫자 아닌 값·NaN은 버림, 좌표는 0..1로 자름.
  - 좌표: 호스트가 스트림 모니터 사각형(캡처 스레드에서 `GetMonitorInfo`, 물리 픽셀)으로 픽셀을 구하고(모니터 마지막 픽셀까지), 가상 데스크톱(`SM_*VIRTUALSCREEN`, 모니터별 DPI 인식 컨텍스트) 기준 0..65535로 정규화(ceil(p×65536/폭): Windows가 floor(a×폭/65536)로 되돌리면 같은 픽셀)해 `MOUSEEVENTF_MOVE|ABSOLUTE|VIRTUALDESK`. 모니터 위치(음수 좌표 포함)·DPI 배율·회전(영상과 사각형 모두 회전 적용 상태)은 호스트만 다루고 폰은 0..1만 씀. 폰: `RemoteViewport`의 확대·이동을 되돌려 0..1(`toPc`, 검은 띠 탭은 무시, 끌기는 가장자리로 붙임).
  - 안전: 초당 120개(버스트 120) 넘는 메시지는 버림(글자는 50자마다 1개 더), 단 마우스 `up`과 `control`은 제한 없음. `up`은 모니터가 바뀌었거나 좌표가 없어도(그땐 이동 없이) 항상 뗌. 조작자 확인·주입은 한 잠금 안에서 하고, 소켓이 닫히면 수신 작업이 끝난 뒤에 조작을 끝냄(끝난 뒤 들어가는 입력 없음). 끌기로 누른 버튼은 조작 끝·소켓 끊김·모니터 변경·조작 시작 시 모두 뗌. SendInput이 일부만 넣으면 그때까지 눌린 키(수정 키)·버튼을 뗌. 잠금 화면(`IsSessionLocked`)이면 주입 안 함. 조작 시작·끝 로그(기기 ID), 시작·끝마다 이름 있는 이벤트 `Local\PocketShell.RemoteControl.{port}` → 트레이가 `GET /api/screen/control`(이 PC만, `{active,device,name}`)을 읽어 조작 중인 동안 빨간 점 아이콘·툴팁 "폰에서 원격 조작 중"·메뉴 "원격 조작 끊기 (기기)"(`POST /api/screen/control/stop`), 시작 때 풍선 알림. 이벤트를 놓쳐도 30초마다 다시 읽음(트레이가 없으면 로그만).
  - UIPI: 호스트가 관리자 권한이 아니고 대상 창(마우스 = 그 점의 최상위 창, 키 = 전경 창)의 프로세스가 관리자 권한(TokenElevation)이면 SendInput이 조용히 버려지므로 `{"type":"notice",message:"관리자 권한 창은 조작할 수 없음 …"}`(5초에 1번). SendInput이 일부만 넣으면(보안 데스크톱 등) "PC가 입력을 받지 않음" 알림.
  - 텍스트 칸 감지(읽기 전용, 한 번에 하나만 — 앞 검사가 안 끝났으면 모름): 클릭·버튼 뗌·Tab/Enter/Esc/수정 키 조합 250ms 뒤 마지막 것만 `ScreenFocus.Editable`: 전경 창이 콘솔(conhost·Windows Terminal)이면 true, 아니면 UI Automation 포커스 요소가 Edit(값 읽기 전용이 아니면) 또는 쓰기 가능한 값을 가진 Document면 true, 다른 컨트롤이면 false, UIA 실패면 전경 스레드의 시스템 캐럿. 1초 넘게 걸리면 모름(안 보냄). → `{"type":"focus",editable}`.
  - 폰 손동작·키보드·클립보드: 19절.
- 브라우저 웹 보기(0.2.132+, `Server/WebForward.cs`): 브라우저 페이지는 frame에 프록시를 걸 수 없어 PC의 localhost 개발 서버만 지원.
  - `POST /api/web/open {port}` (기기 토큰): 그 포트용 HTTPS 리스너를 시작(재사용)하고 `{target, port}`. 포트 = 20000 + 대상 포트(쓰는 중이면 빈 포트). 주소·인증서는 호스트와 같음(SNI로 Tailscale/자체 서명 선택). HTTP/1.1·HTTP/2. 응답에 `pkshell_web` 쿠키(HttpOnly·Secure·SameSite=Lax, 기기별 임의 값, 호스트 실행 동안만). 쿠키는 포트와 무관해 같은 이름의 다른 포트(리스너)에도 감 → 쿠키 없거나 해지된 기기면 401 페이지.
  - `GET /api/web/ports`: PC에서 대기 중이고 `/`가 웹 페이지인 포트(`WebServers.PagesOnly`).
  - 요청은 `http://localhost:포트` + 원래 경로(RawTarget)로 HttpClient 중계(스트리밍, 리다이렉트·쿠키 처리 안 함). Host·Origin은 `localhost:포트`(개발 서버가 다른 Host를 막음), Referer는 localhost로, 우리 쿠키는 빼고 전달. 응답의 X-Frame-Options 제거, CSP의 frame-ancestors 제거, `Location`이 `http://localhost:포트/…`면 상대 경로로.
  - WebSocket(HMR): 개발 서버 쪽 HTTP/1.1 업그레이드를 직접 쓰고 `WebSocket.CreateFromStream`으로 프레임 중계(서브프로토콜 전달). 응답 Accept가 보낸 키와 안 맞아도 101이면 계속(한 PC에서 Vite가 다른 키의 값으로 답한 사례, host.log에 한 번 기록).
  - localhost 연결: 127.0.0.1 → ::1 순, 포트별로 마지막에 된 주소를 먼저(거부된 연결에 Windows가 약 2초 걸림).
  - 웹 앱 CSP에 `frame-src https://<같은 호스트>:*`. 호스트가 멈출 때(업데이트 인계 포함) 리스너 모두 닫음.
  - 페어링된 기기는 이미 셸 전체 권한이 있으므로 경로 샌드박스는 두지 않고 입력만 검증(절대경로, 순수 파일 이름).
- 셸 실행 명령:
  - cmd: `cmd.exe` + 환경변수 `PROMPT=$E]9;9;$P$E\$P$G` (OSC 9;9로 cwd 보고)
  - pwsh/powershell: `pwsh.exe -NoLogo -NoExit -Command <prompt 래핑 스크립트>` — 기존 prompt 함수 결과 앞에 `` `e]9;9;$PWD`e\ `` 를 출력
  - bash(Git Bash/WSL): `PROMPT_COMMAND`로 `printf '\e]7;file://%s%s\e\\' "$HOSTNAME" "$PWD"`
- cwd 추적: 출력 스트림에서 `OSC 9;9;<path>` 와 `OSC 7;file://host/<path>` 를 파싱해 meta.cwd 갱신(출력 바이트는 수정하지 않고 그대로 전달).
- 출력: ConPTY 출력 바이트를 **가공 없이** 모든 연결 클라이언트에 브로드캐스트 + output.vt에 append(AC-2). output.vt가 8MB를 넘으면 앞부분을 잘라 4MB로 유지(잘라낼 때 `\n` 경계 이후부터).
- 신규 클라이언트 attach 시: 먼저 output.vt 전체를 하나 이상의 바이너리 프레임으로 재생 → 이후 실시간 스트림(AC-3). 재생과 실시간 사이에 바이트 누락/중복이 없어야 함(세션 lock 하에 스냅샷+구독).
- 크기 정책(AC-6, 0.2.79+ `SizePolicy.ComputePreferred`): PTY 크기 = 마지막으로 입력한 창의 크기. 아직 아무도 입력 안 했으면 폰(`client=android`)들의 `min`, 폰이 없으면 전체 `min(cols)`, `min(rows)`. 입력한 창이 나가면 다시 이 순서로. (전에는 항상 전체 min이라 폰 63열 + PC 탭 48열이면 폰 오른쪽이 비었음. 지금은 쓰는 창이 제 폭을 다 쓰고, 다른 창은 입력하면 그 창 크기로 바뀜.) 0.2.92+: 터미널이 스스로 보내는 응답(DA·커서 위치·kitty 키보드 플래그·DECRPM·OSC 색·XTVERSION·포커스 in/out, `TerminalReports.IsOnlyReports`)은 입력으로 치지 않음 — Claude Code 시작 때 Windows Terminal이 질의에 답한 것만으로 PC 탭 폭(48열)이 되어 폰 화면이 깨졌음. 클라이언트 0명이면 마지막 크기 유지. 변경 시 `ResizePseudoConsole` 후 모든 클라이언트에 `{"type":"size","cols","rows"}` 통지.
- 재개(AC-10): `POST /api/sessions/{historyId}/resume` → 새 host 세션 생성: 같은 shell, 같은 cwd(마지막 추적값), title 동일, `resumedFrom=historyId`. 새 세션 output.vt는 이전 output.vt 내용 + `\r\n\x1b[0m\x1b[2m── resumed <ISO> ──\x1b[0m\r\n` 으로 시작. 이전 history 항목은 목록에서 제거(새 세션이 대체).
- 종료: 셸 프로세스 종료 시 state=exited, 연결된 클라이언트에 `{"type":"exit","code":N}` 후 WS 유지(클라이언트가 닫음).

## 4. REST API (모두 JSON, camelCase)
| Method | Path | 설명 |
|---|---|---|
| GET | `/api/info` | `{name, version, fp, port, hosts}` |
| GET | `/api/sessions` | `{sessions:[Session...], favorites:[폴더...]}` — host(running) + external + history 모두. 각 항목 `branch`(0.2.193+, 폴더의 `.git`/`HEAD`에서 읽음, 10초 캐시, 저장소 밖이면 없음)·`worktree`(연결된 worktree면 true), 게스트에는 없음. 폰 카드: 폴더 앞 브랜치 배지. `favorites`(0.2.133+, 공유 게스트에는 없음) = 즐겨찾기한 폴더, 추가 순 |
| POST | `/api/favorites` | body `{cwd, on?}` (0.2.133+) → `{favorites:[...]}`. `on:false`면 해제, 생략·true면 추가. 폴더 비교는 대소문자·끝 구분자 무시. `<home>\favorites.json`. 폰·웹 목록은 '최근' 바로 위 '즐겨찾기'에 폴더당 하나(열린 세션 → 최신 기록 → 없으면 새 세션 카드), 그 폴더는 '최근'에서 뺌. '최근'은 20개씩 표시, 끝에 닿으면 다음 20개 |
| GET | `/api/sessions/{id}` | Session |
| POST | `/api/sessions` | body `{shell?, cwd?, title?, cols?, rows?, agent?}` → Session (기본 shell=pwsh 있으면 pwsh 아니면 powershell, cwd=사용자 홈). 없는 Windows cwd는 400. `agent`("claude"/"codex", 0.2.73+)면 셸에 그 명령을 입력, PC에 없으면 400. 0.2.77+: 명령은 창 크기가 정해진 뒤 입력(`HostSession.WriteWhenSized`: 클라이언트 접속·크기 변경 후 0.7초 조용하면, 아무도 안 붙으면 4초 뒤). 120칸으로 시작한 직후 폰(예: 63칸)·PC 탭으로 줄어들면 Claude Code가 입력창·들여쓰기를 옛 폭으로 그려 깨지기 때문. 폰은 마지막 터미널 크기(`UiPrefs.lastGrid`)를 cols/rows로 보냄(`/api/projects`도) |
| POST | `/api/sessions/{id}/resume` | history → 새 Session |
| GET | `/api/sessions/{id}/chat?since=<cursor>` | 채팅 보기(0.2.192+). 실행 중 세션의 AI CLI 대화를 그 CLI의 기록 파일에서 읽음(`AgentChat`, `AgentTranscripts`). 응답 `{status:"ok"\|"unknown"\|"none", agent?:"claude"\|"codex", reason?, transcript?, cursor?, reset?, more?, messages?:[{id, role:"user"\|"assistant"\|"tool", text, time, tool}]}`. `since` 없음·다른 대화 = 파일 끝 4MB에서 최근 300개(`reset:true`), 있으면 그 바이트 뒤부터(한 번에 4MB, 남으면 `more:true`), 쓰는 중인 마지막 줄은 다음 번에. `cursor`=`<대화 키>:<바이트>`, 경로는 내보내지 않음. 매핑: Claude Code = `<claude>\sessions\<pid>.json`(procStart가 프로세스 생성 시각과 같을 때만)의 sessionId → `projects\<폴더>\<id>.jsonl`, Codex = 그 CLI 폴더의 대화형 rollout(exec·하위 에이전트·데스크톱 제외) 중 CLI 시작 뒤에 쓰인 가장 최근 것, 같은 폴더에 Codex CLI가 둘 이상이면 unknown. 확실하지 않으면 `unknown`(다른 세션 대화를 보이지 않음). 게스트는 터미널 읽기와 같이 허용 |
| GET | `/api/sessions/{id}/chat?before=<key>:<offset>` | 0.2.226+. 그 자리 앞의 메시지(최대 100) → `{status, agent, transcript, start, messages}`, `start` = 다음 `before`의 offset. 다른 기록이면 409, 형식 오류 400, 게스트 403 |
| GET | `/api/sessions/{id}/questions` | 내 질문(0.2.226+, `AgentQuestions`). 대화 전체에서 사람이 쓴 메시지, 오래된 것부터 → `{status, agent, reason?, transcript, more, percent, questions:[{id,text,time,images,earlier}]}`. id는 채팅 보기의 메시지 id와 같음. 한 번에 4초까지만 읽고 `more`면 다시 부름. 파일마다 한 번 읽고 이후 덧붙은 부분만 읽음(메모리에만, 최근 8개 파일). 이어진 대화는 두 파일이 서로를 가리킬 때만(`derived-from` via fork + `continued-in`) `earlier`로 붙임. 게스트 403, 질문 글은 로그에 쓰지 않음 |
| POST | `/api/worktrees` | 병렬 작업(0.2.193+, `GitWorktrees`). body `{cwd, name, agent, cols?, rows?}` → Session. name → 슬러그(앞뒤 공백 제거·소문자·공백→`-`, 영문 소문자·숫자·`-_.`만, 영문·숫자로 시작, 40자 이하, `..`·끝 `.`·`.lock` 금지). 메인 체크아웃(`rev-parse --git-common-dir`의 부모) 옆 `<부모>\<저장소 이름>-<슬러그>`가 이미 있으면 409, 없으면 cwd에서 `git worktree add -b <슬러그> <경로> HEAD`(자식 프로세스, 30초 제한, stderr를 그대로 400/409로) 후 그 폴더에서 AI CLI 세션 시작. 커밋 안 한 변경은 원래 폴더에 남음(HEAD에서 분기). 폰: + 메뉴 'worktree로 새 작업'(목록의 Git 폴더 중 선택) 또는 Git 세션 길게 누르기 |
| POST | `/api/worktrees/remove` | body `{cwd}` → `{removed, branch}`. cwd가 연결된 worktree(`.git` 파일 → gitdir에 `commondir`)일 때만, 그 worktree 안에서 실행 중인 host 세션·PC 콘솔이 있으면 409. 메인 체크아웃에서 `git worktree remove <경로>`(--force 없음: 변경·새 파일이 있으면 git 메시지로 409). 브랜치는 지우지 않음. 폰: 끝난 worktree 세션(최근) 길게 누르기 'worktree 정리' |
| GET | `/api/usage` | AI 사용량(0.2.193+, `AgentUsage`, 공유 게스트 403 — `/api/system`과 같음). `{claude?:{today:{input,output,cacheWrite,cacheRead,total}, window?:{start,end,tokens}, estimated:true}, codex?:{limits:[{name:"primary"\|"secondary", usedPercent, windowMinutes, resetsAt?}], plan?, at?}, at}`. 데이터 없는 쪽은 null. Claude = `<claude>\projects\**\*.jsonl`의 assistant 줄 `message.usage`(message.id+requestId 중복 1번), 최근 30시간에 쓰인 파일만, 처음엔 파일 끝에서 거꾸로 30시간 전 항목까지, 이후엔 덧붙은 줄만. 오늘 = 로컬 자정부터. 5시간 구간 = ccusage 방식 추정(시간순, 구간 끝 뒤 첫 항목이 새 구간: 시작 = 그 시각의 정시, 그 정시가 이전 구간 안이면 그 시각; 끝 = 시작+5h, now < 끝이면 현재 구간). 플랜 한도(%)는 로컬에 없어 모름. Codex = 가장 최근 rollout 3개의 끝 2MB에서 마지막 `token_count`의 `rate_limits`(리셋 시각이 지난 창은 뺌). `claude.limits`(0.2.195+): oh-my-claudecode HUD 캐시 `<claude>\plugins\oh-my-claudecode\.usage-cache-anthropic.json`을 읽기만(`ClaudeHudUsage`, lastSuccessAt(없으면 error=false일 때 timestamp)이 30분 이내일 때만, 네트워크 호출 없음, `credentialIdentity` 등 다른 필드는 읽지 않음) → `{weeklyPercent?, weeklyResetsAt?, fiveHourPercent?, fiveHourResetsAt?, buckets[{label, percent, resetsAt?}], at, source:"hud-cache"}`(5시간 값은 `fiveHourPercent/ResetsAt` 또는 `fiveHour:{percent|utilization, resetsAt|resets_at}`, 리셋이 지난 창은 뺌). 45초 캐시. 폰: PC 사용량 줄 아래 한 줄(같은 ⋮ 토글, 60초마다) — 캐시 있으면 `Claude 주 78% · 리셋 12/31 10:00`, 없으면 `Claude 5h 37M · 5h 리셋 01:00(추정)`(오늘이 아니면 날짜 붙임). 누르면 자세히(출처: HUD 캐시 / 이 PC 대화 기록 추정) |
| DELETE | `/api/sessions/{id}` | 완전 삭제: running이면 종료를 기다린 뒤 기록까지 삭제(최근에도 안 남음), history면 삭제. `?folder=1`이면 세션 대신 그 폴더 전체(`/api/folders/delete`와 같음, 0.2.224 전 폰용) |
| POST | `/api/recents/check` · `/clean` · `/restore` | 최근 정리(0.2.224+, 17절). 게스트 403 |
| POST | `/api/folders/check` · `/delete` | 프로젝트 폴더 하나 삭제(0.2.224+, 17.2절). 게스트 403 |
| POST | `/api/sessions/{id}/end` | 종료만: host 세션은 셸을 끝내고 기록을 남김(최근으로 이동, 204; 실행 중이 아니면 409). `ext-<pid>`는 그 콘솔의 셸 프로세스 트리를 종료(서버 자신이 그 콘솔에서 실행 중이면 409) |
| POST | `/api/external/{pid}/adopt` | 외부 콘솔의 cwd(가능하면)·셸 종류로 새 host 세션 생성 → Session (AC-14). cwd를 못 얻으면 사용자 홈 |
| POST | `/api/pair/start` | 2절 |
| POST | `/api/pair/claim` | 2절 |
| GET/DELETE | `/api/devices[/id]` | 2절 |
| GET | `/api/update` | 11.3절 |
| POST | `/api/update/check` | 11.3절 (즉시 확인) |
| POST | `/api/update/apply` | 11.3절 |

## 5. WebSocket 스트림
`wss://<host>:7380/ws/sessions/{id}?client=android|web|cli|qa&cols=N&rows=N[&openPcTab=0|1]`
- `client=web`(0.2.112+): 브라우저 클라이언트. 브라우저 WebSocket은 헤더를 못 붙여 토큰은 `?token=`(`/ws`에서만 허용). 페이지 파일은 psh.exe 내장 리소스(`host/src/Pkshell/Web`, `Server/WebUi.cs`)로 `/`·`/app.js`·`/vendor/*` 등 GET/HEAD만 토큰 없이 서빙(ETag, CSP `script-src 'self'`, `connect-src wss://<Host>`, frame 금지). 그 밖의 경로는 404.
- 웹 앱 설치(0.2.116+): `TailscaleCert`가 `tailscale status --json`의 `CertDomains[0]`으로 `tailscale cert`(관리자 불필요)를 받아 `<home>\tls\tailscale.{crt,key}`에 두고 12시간마다 다시 확인. Kestrel `ServerCertificateSelector`: SNI = 그 이름이면 Tailscale 인증서, 그 외(IP 접속, SNI 없음)는 기존 자체 서명 인증서(폰 앱 지문 핀닝 유지). `GET /api/info`·`POST /api/pair/start`에 `webUrl`(없으면 null). `sw.js`(페이지 파일 network-first, `/api`·`/ws` 제외)는 이름으로 열었을 때만 등록. `PKSHELL_TAILSCALE_CERT=0`이면 끔.
- 서버→클라: **binary** = 원본 출력 바이트. **text** = JSON 제어: `{"type":"size","cols","rows"}`, `{"type":"exit","code"}`, `{"type":"hello","session":Session}`(연결 직후, 재생보다 먼저), `{"type":"replay-end"}`(재생 완료 표시).
- 클라→서버: **binary** = 입력 바이트(UTF-8/VT 그대로 PTY에 write). **text** = `{"type":"resize","cols","rows"}`.
- `cols`/`rows`(쿼리, resize 메시지, `POST /api/sessions` 본문)는 서버에서 1..1000으로 clamp. 쿼리의 0/누락은 "크기 미보고".
- 클라→서버 메시지 1개는 최대 1 MB. 초과 시 서버가 close code **1009**(message too big)로 종료.
- 서버 측 클라이언트별 출력 큐는 4096 청크로 제한. 소비가 밀려 큐가 넘치면 해당 소켓만 close code **4408**("slow consumer")로 종료 — 클라이언트는 재연결하여 replay로 복구(다른 클라이언트는 영향 없음).
- close code 요약: **4401** = 기기 revoke(재연결 중단), **4408** = slow consumer(재연결), **1009** = 메시지 과대, 1000 = 정상 종료.
- external 세션(`ext-<pid>`): 서버가 콘솔 버퍼를 ~200ms마다 폴링, 변경 시 **VT 프레임**(`\x1b[?25l\x1b[H` + 각 행 SGR 16색 + `\x1b[K` + 커서 위치 `\x1b[r;cH` + `\x1b[?25h`)으로 binary 전송. 클라이언트 입력 바이트는 KEY_EVENT로 변환해 `WriteConsoleInputW`(AC-13). SGR 마우스 보고(`ESC [ < … M/m`, 0.2.234+)는 그 콘솔의 입력 모드에 `ENABLE_VIRTUAL_TERMINAL_INPUT`이 켜져 있을 때만 글자 그대로 넣고, 아니면 버림(MOUSE_EVENT 레코드는 Claude Code가 받지 않음). 크기 정책 미적용.
- PC 탭 자동 열기(AC-21): `client=android` 연결이고 `openPcTab`≠0이며 해당 세션에 `cli` 클라이언트가 없고 진행 중인 열기 요청도 없으면 → `wt.exe -w 0 nt --title "<title>" "<psh.exe 경로>" attach <id> --port <서버포트> [--home <PKSHELL_HOME>]` 실행(`--home`은 서버에 PKSHELL_HOME이 설정된 경우만; WT 탭은 서버 환경변수를 상속하지 않으므로 필요). 15초 내 cli 클라이언트가 붙지 않으면 pending 해제. 포커스를 빼앗지 않도록 실행 전후 foreground 창을 기록하고 바뀌었으면 원래 창으로 복귀 시도. host 세션에만 적용.

## 6. 외부 콘솔(보조 모드)
- Claude Code 곁가지 질문 창(`/btw`, 0.2.234+, 2.1.358에서 측정, `core/BtwPanel`): 터미널 모드에서 창을 모양 전체(테두리·✕·`N more`·입력칸·안내 줄·바로 아래 입력칸 구분선)로 엄격하게 찾고 claude 세션에서만 동작.
  - 창 위에서 시작한 스와이프 = 휠 보고(`TerminalViewClient.onScrollStart/onScrollTaken`). Claude는 10~80ms 간격 휠을 가속하므로 120ms마다 한 덩어리로 보냄(n개 = n+2줄, 1개 = 3줄). `N more` 누르기 = 포커스가 창에 있으면 PgUp/PgDn(정확히 한 쪽), 아니면 휠. ✕ = 클릭, 마우스 보고가 없는 기본 렌더러에서는 포커스가 있을 때 Ctrl+X x.
  - 외부 콘솔: PC 폭의 창을 폰 폭의 상자로 다시 배치(`Reflow.layoutPanel`), 110열 이상에서 오른쪽에 붙는 창은 대화 아래 상자로 옮겨 그림(`Reflow.below`). 입력칸에 `⏎`가 있으면(창에 포커스) `PromptBox`가 창의 입력칸을 가리켜 떠 있는 마이크도 그리로 감.
  - 남은 점: 외부 콘솔의 다른 목록(`/skills`, `/config` 등)은 스와이프로 안 움직임. 키 줄의 ↑↓ 사용.
- 열거: 프로세스 이름 `cmd.exe|powershell.exe|pwsh.exe` 중 부모가 위 셸이 아니고(최상위 셸), 호스트 세션의 자손이 아니며, pkshell 자신이 아닌 것. 그중 **사람이 띄운 것**(부모가 WindowsTerminal/OpenConsole/explorer/IDE 등 터미널 런처)이거나 **AI CLI 실행 중**(자손에 claude.exe→`agent:"claude"`, codex.exe→`agent:"gpt"`)인 것만 목록에 낸다 — MCP 서버·에이전트 도구 셸·네이티브 호스트 같은 백그라운드 셸 제외. `PKSHELL_EXTERNAL_ALL=1`이면 필터 없이 전부(QA용). `PKSHELL_EXTERNAL=0`이면 외부 콘솔을 목록에 내지 않고 읽지도 않음(설치본 옆에서 돌리는 시험 호스트용, 0.2.236+). 세션 JSON의 `agent`는 external에만 채워진다.
- 콘솔 API 호출은 **헬퍼 자식 프로세스**에서: `psh console-info <pid...>` → stdout JSON `[{pid,title,cols,rows}]`; `psh console-reader <pid>` → `FreeConsole`→`AttachConsole(pid)`→`CONOUT$`/`CONIN$` 열고, stdout(파이프)에 길이접두 프레임(4바이트 LE 길이 + [2바이트 LE cols + 2바이트 LE rows] + VT 프레임 바이트) 출력. 서버는 콘솔 창 크기가 바뀌면 프레임보다 먼저 `{"type":"size"}`를 방송하고, 새 클라이언트에는 hello 직후·replay 전에 보낸다(외부 콘솔은 클라이언트 크기로 리사이즈하지 않으므로 Android는 PC 행을 폰 폭에 맞게 다시 배치한다), stdin(파이프)으로 입력 바이트 수신(4바이트 LE 길이 + 바이트).
- 색 변환: Windows 속성 FG(B=1,G=2,R=4,I=8) → ANSI 인덱스 `(R?1:0)|(G?2:0)|(B?4:0)`, I면 90번대 아니면 30번대; BG 동일(40/100번대). `COMMON_LVB_UNDERSCORE`→`4`, `COMMON_LVB_REVERSE_VIDEO`→`7`.
- 입력 변환: 출력 가능 문자→유니코드 KEY_EVENT(down+up); `\r`→VK_RETURN; `\x7f`/`\b`→VK_BACK; `\t`→VK_TAB; 단독 `\x1b`→VK_ESCAPE; `\x1b[A/B/C/D`→화살표; `\x1b[H/F`→Home/End; `\x1b[5~/6~`→PgUp/PgDn; `\x1b[3~`→Delete; 0x01~0x1a→Ctrl+문자(VK 'A'+n-1, LEFT_CTRL_PRESSED, uChar=제어문자).

## 7. CLI (`psh.exe`)
- `psh serve [--port N] [--bind ip]... [--discovery-port N]` (`--discovery-port 0` = LAN 검색 끔, 12.2절)
- `psh list` 세션 표(종류/ID/제목/셸/폴더/상태/최근활동)
- `psh new [--shell pwsh] [--cwd D] [--title T] [--attach]` (기본: 생성 후 현재 콘솔에서 attach)
- `psh attach <id>` 현재 콘솔을 VT 입력/출력 모드로 전환(`ENABLE_VIRTUAL_TERMINAL_PROCESSING`, `ENABLE_VIRTUAL_TERMINAL_INPUT`, raw 입력), 콘솔 크기 보고(창 크기 변경 시 resize 전송), 출력 바이트 그대로 stdout에 쓰기. `client=cli`. 분리 단축키: `Ctrl+]` 후 `d`. 세션 exit 시 메시지 출력 후 종료.
- `psh pair` → PIN 발급(12.1절). `--pin`은 호환용으로 허용(효과 없음).
- `psh update [--check] [--force [--kill-working]]` → 11.3절.
- `psh firewall-cleanup [--list]`: Windows가 실행 파일 경로마다 만든 방화벽 허용 규칙 중, 프로그램이 이 앱(`mpta.exe`/`psh.exe`/`PocketShell.exe`)이면서 파일이 없어졌거나 옛 이름 `mpta.exe`인 것을 지운다. 목록 읽기는 권한 불필요, 삭제는 PowerShell을 `runas`로 띄움(UAC). 지금 설치의 규칙은 파일이 있으므로 대상이 아니다.
- `psh devices`, `psh revoke <id>`
- CLI는 `local.token`과 `cert.sha256`을 읽어 `wss://127.0.0.1:<port>`로 접속(핀닝).
- 클라이언트 verb 공통 옵션: `--port N`(우선순위: `--port` > 환경변수 `PKSHELL_PORT` > config.json port), `--home DIR`(> `PKSHELL_HOME` > `%APPDATA%\PocketShell`). `psh serve --port N`은 config.json을 바꾸지 않는다.
- `psh new --no-attach`: 생성 후 세션 id만 출력.

## 8. Android 앱
- Kotlin, minSdk 26, targetSdk/compileSdk 35, 패키지 `com.neststudio.pocketshell`.
- 터미널: Termux `terminal-emulator`/`terminal-view` 소스 vendoring(Apache-2.0, JNI pty 코드 제거). `TerminalSession`을 원격 백엔드(`RemoteTerminalSession`)로 대체: 입력 → WS binary, WS binary → `emulator.append()` + 화면 갱신. truecolor, CJK 폭은 Termux 엔진 그대로.
- 네트워크: OkHttp WebSocket + 지문 핀닝 TrustManager. hosts 시도 순서는 접속 시점의 폰 네트워크로 정함(HostSelector): 폰에 Tailscale VPN(100.64/10 주소)이 켜져 있으면 Tailscale 주소 → 폰 Wi-Fi/이더넷과 같은 서브넷의 LAN 주소 → 나머지, 꺼져 있으면 같은 LAN → 나머지 → Tailscale. 네트워크가 그대로인 동안은 마지막으로 성공한 주소를 먼저 시도함.
- 화면: (1) 페어링 — LAN 검색/주소 입력 + PIN + 지문 확인(12.1절), (2) 세션 목록 — 실행 중 / 외부 / 최근 섹션, 새 세션(셸 선택), 당겨서 새로고침, (3) 터미널 — 특수키 줄(ESC, CTRL(토글), ALT(토글), TAB, ←↑↓→, HOME, END, PGUP, PGDN, `|`, `~`, `/`, `-`), 외부 세션이면 "호스트로 인수" 버튼, history면 열 때 resume 호출.
- 재연결(AC-18): 연결 끊김 시 지수 백오프(1,2,4..최대 10초) 재연결, `onResume`·네트워크 변경 시 즉시 재연결. 재연결 시 emulator reset 후 서버 재생을 받음.
- 한글 IME(AC-17): `TerminalView.onCreateInputConnection`에서 `commitText`/조합 텍스트를 UTF-8로 전송, 조합 중 텍스트는 확정 시 전송.
- 크기: TerminalView의 cols/rows를 연결 쿼리와 `resize` 메시지로 보고.

### 8.1 마크다운 보기와 코드 색 (0.2.237+)
- 파일 보기(`FileViewerActivity`)의 화면은 셋: 보기(마크다운만) / 글 / 편집. 전환은 `core/ViewerMode`. 연필 = 편집, 편집 중 눈 = 보기(마크다운이 아니면 글). 뒤로 = 편집 → 보기 → 닫기. 저장 안 한 편집은 보기에서도 그대로 보이고 위에 "저장 안 됨" 줄과 저장 버튼이 나오며, 화면을 떠날 때만 묻는다. 전환할 때 맨 윗줄의 원문 줄 번호로 자리를 맞추고, 보기에서 밀지 않았으면 편집칸의 자리와 커서를 그대로 둔다. Android가 화면을 없앴다가 되살릴 때는 모드·자리는 상태에, 저장 안 한 편집은 `files/edit-drafts`(`EditDrafts`, 불러온 바이트 + 편집한 글)에서 되살린다. 저장의 비교 기준은 처음 불러온 바이트라 충돌 확인은 그대로다.
- 그리기: `core/MdDoc`이 commonmark 결과를 블록으로 나누고(원문 줄 번호 포함, 목록은 8개씩), `ui/MdRender`(Markwon + 콜아웃·체크 상자·HTML 태그·각주·문서 안 링크)가 글로 만들고, `ui/MdView`(RecyclerView)가 줄로 보여 준다. 백그라운드에서 만들어 첫 60개부터 나온다. 긴 코드(60줄씩)와 표(한 행씩)는 여러 줄로 나뉘지만 옆으로는 함께 밀린다. 1,500자가 넘는 코드 줄과 3,000자가 넘는 문단은 나눠서 그린다. 너무 깊게 겹친 문서는 글로 보여 준다.
- 코드 색: `core/CodeHighlight`(C#, Kotlin, Java, Python, JS/TS, JSON, YAML, INI, HTML/XML, CSS, C/C++, Go, Rust, Bash, PowerShell, bat, SQL, diff, 마크다운). 모르는 언어는 색 없음. 챗과 같은 것을 쓴다.
- 편집칸: 마크다운이면 보이는 줄 근처만 제목·코드·링크·목록 표시에 색(`MdSourceColors`, 입력이 멈추고 0.2초 뒤, 200,000자까지). 글자 크기에 영향이 없는 색만 써서 한글 조합과 줄 배치를 건드리지 않는다.
- HTML은 자주 쓰는 태그만 해석하고 모르는 태그(`List<String>` 같은 것)는 쓴 그대로 보인다. 문서가 정한 색(`<font color>`, `style="color:…"`)은 배경과 대비 4.5:1이 될 때까지 밝게 한다.
- 색 규칙: `core/MdPalette` 한 곳. 글자색은 모두 쓰이는 배경에서 대비 4.5:1 이상(`MdPaletteTest`). 색만으로 구분하지 않는다(제목 = 크기, 링크 = 밑줄, 콜아웃 = 이름, diff = +/−, 주석 = 기울임). 앱은 어두운 테마만 있다.

| 요소 | 색 | 출처 |
|---|---|---|
| 제목 1 / 2 (밑줄선) | `#79C0FF` / `#D2A8FF` | 단계마다 다른 색 = Obsidian Minimal, 선 = github-markdown-css, 값 = Primer |
| 제목 3 / 4 / 5 / 6 | `#7EE787` / `#F2CC60` / `#A5D6FF` / `#9198A1` | 값 = Primer, 6단계 흐림 = github-markdown-css |
| 굵게, 기울임 | 본문색 + 모양 | github-markdown-css |
| 취소선 | `#9198A1` | Primer 흐린 글자 |
| 인라인 코드 | `#FFA657` / 배경 `#232830` | 따로 색을 주는 방식 = VS Code Dark+·Glow, 값 = Primer |
| 링크, PC 경로 | `#6CB4FF` + 밑줄 | 앱의 기존 규칙 |
| 목록 점·번호 | `#F2CC60` | Primer `pl-ml` |
| 체크 상자 | 끝남 `#3FB950` + 표시, 남음 테두리 | Primer |
| 인용 | `#A3A9B2`, 막대 `#3D444D` | github-markdown-css(글자는 앱의 보조색) |
| NOTE 참고 / TIP 팁 / IMPORTANT 중요 / WARNING 경고 / CAUTION 주의 | `#4493F8` / `#3FB950` / `#AB7DF8` / `#D29922` / `#F85149` | github-markdown-css |
| 표 | 머리 `#232830`, 짝수 행 `#15181D`, 선 `#3D444D` | github-markdown-css의 방식, 앱의 배경 |
| `<kbd>` / `<mark>` | `#F0F6FC` / 흰색 + `#6B4E0A` | github-markdown-css(mark 배경은 불투명하게) |
| 키워드 | `#FF7B72` | Primer `pl-k` |
| 문자열 | `#A5D6FF` | Primer `pl-s` |
| 주석 | `#9198A1` 기울임 | Primer `pl-c` |
| 숫자, 상수, 키·속성 | `#79C0FF` | Primer `pl-c1` |
| 함수, 주석 태그·전처리 | `#D2A8FF` | Primer `pl-en` |
| 형식, 변수 | `#FFA657` | Primer `pl-v` |
| HTML 태그, CSS 선택자 | `#7EE787` | Primer `pl-ent` |
| diff 추가 / 삭제 | `#AFF5B4` + `#033A16` / `#FFDCD7` + `#67060C` | Primer `pl-mi1` / `pl-md` |

  본 것(색 값과 규칙만 참고, 코드는 가져오지 않음): sindresorhus/github-markdown-css(MIT, GitHub Primer 색), microsoft/vscode Dark+(MIT), charmbracelet/glamour `dark`(MIT), kepano/obsidian-minimal(MIT), noties/Markwon·Prism4j Darkula(Apache-2.0, Markwon은 이미 쓰는 라이브러리). 새 라이브러리 없음.

## 9. QA 드라이버 (`qa/Pkshell.QA`)
- 임시 `PKSHELL_HOME` + 테스트 포트(예: 7391)로 `psh serve`를 자식 프로세스로 실행, 시나리오별 AC 체크, 결과를 `qa/out/report.md` + 콘솔 표(PASS/FAIL/SKIP + 증거)로 출력. 실패 시 exit code 1.
- 시나리오는 AC 번호별 함수. Android 렌더링은 `android` 모듈 JVM 단위테스트(`gradlew test`)가 담당하고, QA 드라이버는 adb 기기가 연결돼 있으면 APK 설치·실행 스모크까지 수행.

## 10. 호스트 구현 확정 사항 (계약 보충, host 구현 기준)
- 폴더 삭제: 허용 조건과 옮기는 방법은 17.2절(0.2.224+). 폴더를 옮긴 뒤 그 폴더의 AI 대화 기록도 휴지통으로 보낸다(`AgentHistory`): Claude Code `<CLAUDE_CONFIG_DIR 또는 ~\.claude>\projects\<폴더 경로의 영숫자 외 문자를 '-'로>`와 그 이름에 `-`가 붙은 하위 폴더용 항목 중, 각 *.jsonl의 대화를 시작한 cwd(줄 자체의 첫 cwd)가 모두 이 폴더 안인 것(cwd 기록이 없으면 이름이 정확히 같을 때만), Codex `<CODEX_HOME 또는 ~\.codex>\sessions|archived_sessions\**\*.jsonl` 중 첫 줄(session_meta)의 cwd가 이 폴더 안인 것. 못 옮긴 항목이 있으면 500 + 개수. 세션 목록의 `folderDeletable:true`(프로젝트 루트 바로 아래 폴더, external 제외)는 0.2.224 전 폰만 본다. PocketShell이 만든 폴더라는 뜻이 아니다.
- 폰 세션 목록 길게 누르기(`SessionActions`): 실행 중 host = 세션 종료 / 세션 삭제 / (가능하면) 세션과 폴더 삭제, 기록 = 기록 삭제 / 세션과 폴더 삭제, PC 콘솔 = 세션 종료만. 모두 확인 창을 거친다.
- 응답 코드: 성공 GET/POST = 200 + JSON(`POST /api/sessions`, resume, adopt 포함). `DELETE /api/sessions/{id}`, `DELETE /api/devices/{id}` = 204(본문 없음). 없음 = 404, history가 아닌 세션 resume = 409, 셸 실행 실패 등 = 400. 오류 본문 `{"error":"..."}`.
- local 토큰 전용 엔드포인트(`pair/start`)에 기기 토큰으로 접근하면 401(403 아님).
- `GET /api/devices` → `{"now","canRevoke","devices":[{id,name,createdAt,revoked,connected,lastSeenAt,self,guest,sessionTitle,expiresAt}]}` (tokenSha256은 노출하지 않음). `connected` = 지금 열린 WS(터미널·PC 화면·웹 터널)나 대기 중인 `/api/events`가 있음. 그 밖의 요청은 `lastSeenAt`만 갱신. `self` = 묻는 기기. `canRevoke`(0.2.231+) = 묻는 쪽이 DELETE를 쓸 수 있음(없거나 false면 앱은 "PC에서 해제" 안내). revoke는 항목을 삭제하지 않고 `revoked:true`로 표시.
- `POST /api/sessions` 본문은 생략 가능. `shell:"pwsh"`인데 pwsh.exe가 PATH에 없으면 powershell.exe로 대체하고 Session.shell은 실제 값 `"powershell"`. title 기본값 = shell, cols/rows 기본 120x30.
- WS(host 세션) 순서: `hello` → 재생 binary 프레임(64KB 단위) → `replay-end` → `{"type":"size"}`(현재 PTY 크기, 항상) → 실시간. exited/history 세션에 붙으면 재생 후 `exit`이 온다. `client` 값이 android/cli/qa가 아니면 qa로 취급. cols/rows 미지정(0) 클라이언트는 크기 계산에서 제외.
- WS(external): `hello` → 마지막 프레임(있으면) → `replay-end` → 변경 시 프레임. 헬퍼 종료 시 `{"type":"exit","code":N}`.
- 외부 콘솔 목록은 2초 캐시. `console-info`가 정보를 못 얻는 프로세스(콘솔 없음)는 제외. external `cwd`는 PEB에서 best-effort(실패 시 빈 문자열).
- 서버 정상 종료 시 실행 중 host 세션 셸을 종료하고 history로 남긴다. 강제 종료/재부팅 후에는 시작 시 state=running인 meta를 exited(history)로 변환.
- attach CLI 분리 키 감지는 원시 `0x1d` 외에 win32-input-mode 시퀀스(`ESC[Vk;Sc;Uc;Kd;Cs;Rc_`, ConPTY가 `?9001h`를 요청하면 콘솔이 보냄)도 인식한다. 입력은 가공 없이 전달.
- ESC만으로 된 입력은 호스트가 win32-input-mode ESC 키(누름+뗌)로 바꿔 ConPTY에 쓴다(`EscapeKey`, `HostSession.WriteInput`). ConPTY는 win32 시퀀스를 한 번이라도 받으면(Windows Terminal의 `psh attach`에서 친 키) 그 뒤로 단독 `0x1b`를 시퀀스의 시작으로 보고 붙잡아 두어, 폰·웹의 ESC가 프로그램에 닿지 않는다.

## 11. 자동 업데이트 (PC 호스트 + Android)
### 11.1 버전 단일 출처
- 저장소 루트 `version.properties`: `versionName=0.1.1-alpha`, `versionCode=2` (정수, 릴리스마다 +1).
- 호스트: csproj가 이 파일을 읽어 `InformationalVersion`=versionName 설정. `GET /api/info`의 `version`=versionName.
- Android: gradle이 읽어 `versionName`/`versionCode` 설정. git 태그 = `v<versionName>`.
- 비교: SemVer 2.0 (prerelease 포함, `0.1.1-alpha < 0.1.1 < 0.1.2-alpha`). 숫자 식별자는 숫자 비교.

### 11.2 업데이트 소스
- GitHub Releases: `GET https://api.github.com/repos/MrDH1004/PocketShell/releases?per_page=10` (prerelease 포함, draft 제외), 가장 높은 SemVer 태그 선택. 환경변수/설정 `PKSHELL_UPDATE_URL`(호스트), 앱 디버그 설정으로 URL 대체 가능(QA용 로컬 서버). User-Agent: `pocketshell-updater`.
- 자산 이름 규칙: `pocketshell-android-v<ver>.apk`, `pocketshell-host-win-x64-v<ver>.zip`.
- 무결성: 자산의 `digest`(`sha256:<hex>`) 필드와 다운로드 파일 SHA-256 일치 필수. digest 없으면 같은 릴리스의 `SHA256SUMS.txt`(`<hex>  <name>`)로 대체, 둘 다 없으면 업데이트 거부.

### 11.3 PC 호스트
- `serve` 시작 시 + 3시간마다 확인. 트레이 메뉴 "업데이트 확인…"으로 수동 확인·설치(새 버전이 있으면 "업데이트 설치 (vX)…"로 바뀌고, PC 세션 실행 중이면 종료 후 설치할지 물음).
- 트레이 업데이트 창(`UpdateForm`): 새 버전을 알게 되면 버전마다 한 번(`<home>\tray-update-prompted`에 기록, 트레이 재시작 후에도 유지) "지금 설치 / 나중에"를 묻는다. 설치를 시작하면 같은 창이 `GET /api/update`를 0.4초마다 읽어 4단계로 보여 준다(`UpdateProgress.Describe`): 1 다운로드(`downloaded`/`total`, %) → 2 설치 준비(`step` verify·extract) → 3 교체(state applying, 또는 서버가 응답하지 않고 설치 폴더가 아직 이전 빌드) → 4 다시 시작(응답 없음 + 설치 폴더가 새 빌드) → 완료(`current` = 대상 버전). 창을 닫아도 설치는 계속된다. 묻는 중에 호스트가 스스로 설치를 시작하면(auto, 마지막 세션 종료) 진행 화면으로 바뀐다. 서버가 2분 넘게 응답하지 않으면 실패로 표시. 완료 후 트레이는 "설치 완료"를 3초 보여 준 뒤 새 파일로 다시 시작하고(재시작 힌트는 그동안 보관), 새 트레이가 "업데이트 완료: vX" 풍선을 1회 띄운다.
- `GET /api/update` 필드: `{current, latest, state, error?, mode, step?, downloaded?, total?}`. `mode`는 auto|notify|off. `step`(download|verify|extract)·`downloaded`·`total`(바이트, 서버가 크기를 알려 줄 때)은 state=downloading일 때만 있다. `psh update`도 기다리는 동안 다운로드 진행을 한 줄씩 출력하고, 다운로드 중에는 90초 제한을 다시 센다.
- 트레이 단일 실행 뮤텍스는 데이터 폴더별이다: `PKSHELL_HOME`을 지정해 띄운 트레이(다른 서버용)는 기본 트레이와 함께 실행된다. 폰 앱도 세션 목록이 보일 때 3시간마다 확인(설정 `autoUpdate`: `"auto"`(기본) | `"notify"` | `"off"`).
- 새 버전 발견 → `%PKSHELL_HOME%\updates\<ver>\`에 zip 다운로드·검증·압축 해제(staging).
- 세션 유지(0.2.98+): 세션마다 셸과 ConPTY를 `psh pty-hold <세션폴더\pty.json>` 프로세스(홀더)가 쥔다. 호스트는 현재 사용자 전용 이름 있는 파이프(`pocketshell-pty-<guid>`, overlapped)로 입력·크기·종료를 보내고 출력·종료 코드를 받는다(프레임: 종류 1바이트 + 길이 int32 LE + 내용; H 인사(프로토콜 버전, 셸 pid)·O 출력·X 종료·F 시작 실패 / I 입력·R 크기·K 종료). 홀더는 호스트가 없는 동안 출력을 최근 4MB까지 모아 두었다가 다음 호스트에 보낸다. 업데이트 인계 때 기존 호스트는 파이프만 놓고(`SessionManager.Detach`, meta.json은 running 유지) 새 호스트가 시작하면서 `pty.json`의 파이프로 다시 붙는다(셸 pid 그대로). 호스트가 죽어도 같다. 홀더는 핸들을 상속하지 않고 창 없이(`CREATE_NO_WINDOW`) 시작하며, 셸이 끝나면 호스트에 알리고 종료(호스트가 없으면 10분 기다림). 홀더를 못 띄우면 예전처럼 호스트 안에서 ConPTY 실행. 서버 중지(트레이·Ctrl+C)는 예전처럼 세션을 끝낸다. 홀더 밑의 셸은 PC 콘솔(외부) 목록에서 빠진다(부모가 psh.exe). 홀더 로그는 세션 폴더 `pty.log`.
- 적용 조건: 호스트 안에서 도는 세션(0.2.97 이하 호스트가 만든 것, 홀더 시작 실패) 0개. 홀더 세션은 막지 않는다. auto 모드는 그런 세션이 없으면 바로 자동 적용, 있으면 끝날 때까지 대기.
- `POST /api/update/apply {force?:bool, killWorking?:bool}` (local 토큰 또는 기기 토큰): 호스트 안에서 도는 세션이 있고 force가 아니면 409 `{error, runningSessions, workingAgents, sessions[{id, title, agent, agentState}]}`. force여도 AI CLI가 작업 중(`working`)인 세션이 있으면 killWorking 없이는 같은 409(확인을 한 번 더 받기 위함). 트레이·폰·CLI는 끝날 세션 목록을 보여 주고, 작업 중인 세션이 있으면 별도 확인을 한 번 더 받는다. 자동 적용은 force 없이 호출하므로 세션이 있으면 기다린다. `GET /api/update` → `{current, latest, state: "none"|"available"|"downloading"|"ready"|"applying"|"error", error?}`. `/api/info`에 `update` 동일 객체 포함.
- 적용 절차: 설치 폴더의 기존 파일을 `*.old`로 rename(실행 중 exe/dll도 rename 가능) → staging 파일 복사 → 같은 인자로 새 `psh serve` 실행 → 새 프로세스가 `/api/info` 응답하면 기존 프로세스 종료. 새 프로세스 시작 실패 시 `*.old` 복원 후 기존 프로세스 유지(롤백). 업데이트가 커밋된 뒤(기존 프로세스 종료 후)에만 `*.old` 삭제.
- CLI: `psh update [--check] [--force [--kill-working]]`.
- 구현 확정 사항(host):
  - 설정: `config.json`의 `autoUpdate`, `updateUrl`(피드 URL, 환경변수 `PKSHELL_UPDATE_URL`이 우선), 확인 주기는 환경변수 `PKSHELL_UPDATE_INTERVAL_SEC`(기본 3시간, QA용).
  - 모드: `auto` = 발견 즉시 다운로드·검증 후 유휴 시 자동 적용, `notify` = `available`까지만(다운로드는 apply 시), `off` = 백그라운드 확인 없음(명시적 check/apply는 동작).
  - `POST /api/update/check` → 즉시 피드 확인 후 `GET /api/update`와 같은 객체. `POST /api/update/apply` 성공 = 200 + 같은 객체(적용은 비동기), 더 새 버전 없음 = 400. 피드는 호스트 자산(`pocketshell-host-win-x64-v<ver>.zip`)이 있는 릴리스 중 최고 버전을 고른다.
  - staging: `%PKSHELL_HOME%\updates\<ver>\app\` + 다운로드한 zip + `.ready`(검증된 sha256). `.ready` staging 재사용 시 보관된 zip을 다시 해시해 일치할 때만 그 zip에서 `app\`을 다시 풀어 사용(불일치·zip 없음 → 재다운로드). psh.exe 위치는 zip 루트 또는 단일 최상위 폴더(최초·재사용 동일 규칙). 현재 버전 이하의 staging은 시작 시 삭제.
  - 포트 인계: 기존 프로세스가 WS를 1012로 닫고 Kestrel·UDP 검색 소켓을 정지(포트 해제) → 세션 파일 핸들 해제 → 파일 교체(`*.old`) → 같은 인자로 새 `psh serve` 실행(환경변수 `PKSHELL_UPDATE_PARENT_PID`=기존 pid) → 새 프로세스는 바인드 실패 시 20초간 재시도, 기존 프로세스는 루프백 `/api/info`(지문 핀닝)가 **새 버전**을 보고하면 종료(30초 제한). 실패(새 프로세스 종료/시간 초과/버전 불일치) 시 새 프로세스 kill → `*.old` 복원 → 같은 프로세스에서 리스너 재개·세션(history) 재로드, state=`error`. 롤백된 버전은 같은 프로세스에서 자동 재적용하지 않는다(명시적 apply는 재시도).
  - 커밋 규칙: 업데이트는 기존 프로세스가 인계에 성공해 **종료한 시점에 커밋**된다. 그 전까지는 기존 프로세스가 롤백할 수 있으므로 업데이트로 실행된 새 프로세스(`PKSHELL_UPDATE_PARENT_PID` 설정)는 기존 pid가 종료하기 전에는 어떤 `*.old`도 지우지 않는다(시작 시 정리 생략, 기존 pid 종료 후에만 정리, 60초 내 종료하지 않으면 정리하지 않고 다음 시작에 맡김). 일반 시작(`PKSHELL_UPDATE_PARENT_PID` 없음)은 시작 시 정리.
  - `*.old` 정리 대상: 교체 시 설치 폴더에 기록하는 매니페스트 `pocketshell.update-files.txt`(교체한 상대 경로 목록, 자기 자신 포함, 다른 파일과 같은 방식으로 `*.old` 백업·롤백)에 있는 파일 `X` 중 `X`가 존재하는 `X.old`만 삭제. 매니페스트가 없으면 아무것도 지우지 않고, 목록에 없는 사용자 `*.old` 파일은 건드리지 않는다.
  - 롤백 방어: 백업이 있어야 할 파일의 `X.old`가 없으면 `X`를 삭제하지 않고(현재 파일 유지) 실패로 기록해 `error` 메시지(restore problems)에 포함.

### 11.4 Android
- 앱 시작 시(하루 1회 제한) + 세션 목록 메뉴 "업데이트 확인"에서 확인.
- 새 버전 → 다이얼로그(버전, 릴리스 노트) → 다운로드(앱 캐시) → SHA-256 검증 → FileProvider URI로 설치 인텐트(`REQUEST_INSTALL_PACKAGES`, 출처 허용 미설정 시 설정 화면 안내). 서명 키가 같아야 덮어쓰기 설치됨(릴리스는 동일 키로 서명).
- 받을 곳 두 군데를 동시에 확인: 페어링된 PC 호스트(같은 망, `GET /api/app/android` → `{version,name,size,sha256}`, APK는 `GET /api/app/android/apk`, GitHub 조회 한도와 무관)와 GitHub Releases. 다이얼로그 버튼 "PC에서 받기 (같은 망)" / "GitHub에서 받기"(있는 것만). 둘 다 SHA-256 검증. **지금은 PC(같은 망) 받기를 꺼 둠**(`AppUpdateController.PC_SOURCE = false`): GitHub에서만 확인·다운로드. 호스트는 설치 폴더 `android\pocketshell-android-v<ver>.apk` 중 최신을 내줌(릴리스 zip에 포함).
- 세션 목록에 PC 호스트 업데이트 상태 표시(`/api/info.update`), "PC 업데이트 적용" 버튼(세션 실행 중이면 확인 후 force).

### 11.5 릴리스 스크립트
- `scripts/release.ps1 -Version <x.y.z[-pre]>`: version.properties 갱신(versionCode+1) → host publish(win-x64, framework-dependent) zip → APK 빌드(같은 서명 키) → 설치 파일 `PocketShell-Setup-v<ver>.exe`(Inno Setup 6, `installer/PocketShell.iss`: 사용자 폴더 설치, .NET 8 런타임 없으면 설치, 끝에 `PocketShell.exe --pair`로 PIN 창 열기; 자동 업데이트는 계속 zip 사용) → SHA256SUMS.txt → 커밋·태그·푸시 → `gh release create`(prerelease 여부는 버전에 `-`가 있으면 true).

## 12. PIN 페어링 + LAN 검색
### 12.1 PIN 페어링
- `POST /api/pair/start {mode:"pin"}` (local 토큰) 또는 `psh pair` → `{pin:"123456", expiresAt, fpShort, hosts, port}`. PIN: 암호학적 난수 6자리, 5분 만료, 일회용. 동시에 유효한 PIN은 1개(새로 발급하면 이전 PIN 폐기).
- `fpShort`: 인증서 SHA-256 앞 8바이트를 `XXXX-XXXX-XXXX-XXXX`(대문자 hex) 형식으로 표시. PC 콘솔에 PIN과 함께 크게 출력.
- 폰: 호스트 주소(LAN 검색 결과 선택 또는 IP 직접 입력) + PIN 입력 → TLS 연결해 서버 인증서 지문을 받아(TOFU) `fpShort`를 화면에 표시하고 PC 화면과 같은지 사용자 확인 → `POST /api/pair/claim {pin, deviceName}` (인증 없음) → `{deviceId, token, fp}`. 이후에는 저장된 fp로 핀닝.
- 무차별 대입 방지: PIN 실패 5회면 해당 PIN 즉시 폐기(새로 발급해야 함). 원격 IP별 claim 실패 10회/10분 초과 시 429. 실패는 로그에 기록.
- 한계(문서화): 6자리 PIN은 능동 MITM에 대해 PAKE 수준의 보호를 주지 못함 → fpShort 육안 비교로 보완, LAN/Tailscale 전용.
- code 모드(2절, 로컬 도구·QA 전용)는 유지. claim body는 `code` 또는 `pin` 중 하나.
- 구현 확정 사항(host): claim 응답은 code/pin 모두 `{deviceId, token, fp}`. IP별 실패 한도(10회/10분 → 429)는 code·pin claim 실패를 합산하며, 한도 초과 중에는 올바른 PIN/code도 429. 틀린 PIN·만료·폐기 = 401. `pair/start` 본문 생략 또는 `mode`≠`"pin"`이면 code 모드 응답 `{code, expiresAt}`.

### 12.2 LAN 검색
- 호스트가 UDP 7381(설정 가능)에서 대기, 사설 IPv4 인터페이스에만 바인딩. 요청 데이터그램 `PKSHELL?1` → 응답 JSON `{"v":1,"name","hosts":[...],"port":7380,"fpShort"}` (토큰·민감정보 없음).
- 구현 확정 사항(host): 바인딩 대상 = 서버 bind 목록 중 사설 IPv4(10/8, 172.16/12, 192.168/16) + 127.0.0.1(로컬 도구용, 외부 노출 없음). Tailscale CGNAT·0.0.0.0에는 바인딩하지 않음. 포트: `--discovery-port N` > `config.json` `discoveryPort`(기본 7381), 0이면 끔. 바인드 실패는 경고만(서버는 계속).
- 폰: 각 Wi-Fi 브로드캐스트 주소(및 255.255.255.255)로 전송, 1.5초간 응답 수집해 목록 표시. Tailscale은 IP 직접 입력.

## 13. 트레이 앱 (PocketShell.exe)
- `host/src/PocketShell.Tray` (WinForms, WinExe). 설치 폴더에 `psh.exe`와 함께 배포(릴리스 zip에 둘 다 포함).
- 실행 시 `psh serve`를 창 없이(CreateNoWindow) 시작. 단일 인스턴스(`Local\PocketShell.Tray`).
- 실행 여부 = `psh serve`가 잡는 이름 있는 뮤텍스 `Local\PocketShell.Serve.{port}` 존재 여부(CLI·업데이트 핸드오프로 뜬 서버도 인식).
- 중지 = 이벤트 `Local\PocketShell.Stop.{port}` 신호 → 서버가 Kestrel을 정상 종료(세션 정리) 후 종료.
- 감시: 사용자가 중지하지 않았는데 서버가 없으면 약 4초 뒤 재시작, 5분에 3회 넘으면 중단하고 풍선 알림.
- 메뉴: 상태, 휴대폰 연결 (PIN)…(`POST /api/pair/start {mode:pin}`을 local.token + cert.sha256 핀닝으로 호출해 PIN·지문·주소·만료 카운트다운 표시), 서버 시작/중지, 데이터·로그 폴더, Windows 시작 시 자동 실행(HKCU Run `PocketShell`, 첫 실행 때 켬), 종료(서버도 중지).
- 로그: `%APPDATA%\PocketShell\logs\tray.log`.

## 14. AI CLI 상태와 작업 알림
- 대상: AI CLI(claude, codex)가 도는 실행 중 세션. 호스트 세션과 외부 콘솔 모두.
- 상태(`agentState`): `working`(작업 중) / `waiting`(선택지를 묻고 멈춤) / `done`(질문 없이 멈춤) / 없음(모름).
- 판정(`ActivityTracker`): 문구가 아니라 화면 변화로 본다(CLI 버전마다 문구가 다름).
  - 화면이 3초 이상, 3번 이상 계속 바뀌면 working. 6초 동안 안 바뀌면 멈춤.
  - 호스트 세션에서 "바뀜"은 화면의 글자가 실제로 달라진 것만(`VtScreen.Fingerprint`). 창 제목만 깜박이는 출력(Codex가 승인을 기다리며 `[ ! ] Action Required`를 반복)이나 색만 바꾸는 출력은 세지 않는다.
  - 멈췄는데 마지막 작업 뒤에 입력이 있었으면(사용자가 벌써 다음 지시를 치는 중) 알리지 않고 상태만 비운다.
  - 입력 직후 1.5초 안의 변화는 입력 반향이라 작업으로 세지 않는다. 호스트를 거친 입력(폰, PC 탭)과, 외부 콘솔은 이 PC에서 터미널 앱이 앞에 있고 키보드·마우스 입력이 방금 있었던 경우.
  - 멈춘 순간 화면을 읽어 선택지가 있으면 waiting, 없으면 done. 작업 구간 없이 바로 뜬 질문은 화면이 2초 잠잠해진 뒤 읽는다.
- 화면 읽기: 외부 콘솔은 콘솔 버퍼(`ConsoleScrollback.WindowText`). 호스트 세션은 ConPTY 출력이 커서 이동·지우기로 그려지므로 `VtScreen`이 격자에 재생해 글자를 얻는다(색·모드는 무시). 줄이 끝 칸까지 찬 뒤의 줄바꿈 보류는 커서 이동·지우기만 풀고 색 변경은 풀지 않는다(Codex가 긴 선택지를 터미널 줄바꿈에 맡김).
- `GET /api/sessions/{id}/screen`: 호스트가 읽은 화면(글자 줄, text/plain). 질문이 어떻게 보였는지 확인하는 용도.
- 선택지(`PromptDetector`): 강조 표시(❯ › ▶ ▸)가 붙은 줄과, 그 글자 열에 맞춰 위아래로 붙은 줄들. 2개 이상.
  - 번호형(`1. Yes`): 키 = 그 번호, Enter 불필요.
  - 화살표형(번호 없음, 아래에 `Enter to confirm` 같은 키 안내 필요): 키 = 강조된 줄에서 그 줄까지의 화살표, `enter=true`.
  - 긴 선택지가 접혀 더 깊이 들여쓴 줄(`(shift+tab)`)은 바로 위 선택지에 붙인다(끊기면 그 아래 선택지를 놓침).
  - 질문 문구: 선택지 위 12줄 안에서 `?`로 끝나는 가장 가까운 줄, 없으면 가장 가까운 글자 줄.
  - 선택지 아래에 글자 있는 줄이 6줄 넘으면 예전 출력으로 본다. 답한 질문이 화면에 남아 아래에 새 출력이 쌓인 경우도 다시 묻는 것으로 보지 않는다.
- API
  - `GET /api/sessions`, `/api/sessions/{id}`: `agentState`, `agentStateSince`, `prompt{id, question, options[{key, enter, label}], permission?}`.
    - `prompt.id`(0.2.195+): 세션이 질문에 멈출 때마다 새로 붙는 값(같은 질문이 다시 떠도 새 id). 이벤트의 prompt와 같다.
    - `prompt.permission`(0.2.195+, `PermissionPrompt`): 도구·명령 권한 요청일 때만 `{tool, detail, allow, always?, deny}`(선택지 번호). 질문이 묻는 말(`do you want to|would you like to|allow|approve|permission|proceed`)이고 Yes류·No류 선택지가 둘 다 있을 때. always = Yes로 시작하면서 `don't ask again|always|for this session|accept edits…`. tool/detail = Claude의 `● Tool(인자)` 줄, Codex는 질문 아래 `$ 명령`(Shell) / `Destination:`(Edit).
  - `POST /api/sessions/{id}/answer {promptId, option}`(0.2.195+, 권한 버튼): 세션 잠금 안에서 (1) 지금 waiting이고 그 prompt.id인지, (2) 화면을 지금 다시 읽어 같은 질문·선택지·키·아래 줄 수인지 확인한 뒤 waiting을 바로 끝내고(두 번째 답은 거부) 그 선택지 키를 친다(`enter`면 150ms 뒤 Enter). 아니면 409 `{error, reason: not-waiting|screen-changed|no-such-option}`, 아무것도 치지 않음. screen-changed면 지금 화면의 질문(새 id)으로 바꾸거나 상태를 비운다. 공유 게스트는 403(`ShareAccess` 목록에 없음).
  - `GET /api/info`: `agents{working, waiting, done}`.
  - `GET /api/events?after=<seq>&wait=<초, 최대 50>`: 멈춤 이벤트 롱폴. 응답 `{epoch, seq, events[{seq, sessionId, title, agent, state, prompt, preview?, time}]}`. `preview`는 done일 때 에이전트가 마지막에 쓴 줄들(`AgentPreview`: 입력 칸 위에서 마지막 글머리표(● • ⏺)부터 최대 5줄·400자, 구분선·소요 시간 줄·오른쪽 정렬 안내·사용자 입력 줄 제외). `after=-1`은 현재 seq만 알려 준다. `epoch`이 바뀌면 호스트가 재시작한 것(seq가 처음부터).
  - `POST /api/sessions/{id}/input {text, enter}`: 세션을 열지 않고 입력. Enter는 150ms 뒤 따로 보낸다(TUI가 한 덩어리를 붙여넣기로 보고 줄바꿈으로 처리하는 것을 막음). 외부 콘솔은 이미 읽고 있는 것만.
- 폰
  - `&chats=1`(0.2.216+): 챗 답이 끝난 이벤트도 받음(sessionId `chat-<챗 id>`). 이 값이 없는 옛 앱에는 가지 않는다. 폰은 `chat-` 알림을 누르면 그 챗을 연다. 보고 있는 챗은 알리지 않는다.
  - `AgentWatchService`(포그라운드 서비스, specialUse): PC마다 `/api/events` 롱폴 1개. waiting은 선택지 버튼(3개까지; 4개 이상이면 앞의 2개 + 세션을 여는 "선택지 n개 보기"), done은 미리보기 + 답장(RemoteInput, 자주 쓰는 문구가 칩으로 붙음) + "이 세션 알림 끄기". 보고 있는 세션과 알림을 끈 세션은 띄우지 않는다. 푸시 서버가 없어 폰이 직접 기다리는 구조라 고정 알림이 필요하고, Doze 중에는 늦을 수 있다.
  - 고정 알림은 PC별 마지막 롱폴 결과를 보여 준다: 모두 성공 "PC n대 연결됨", 실패 "연결 안 됨: 이름", 404(0.2.59 미만) "PC 업데이트 필요: 이름", 401 "다시 연결(PIN) 필요: 이름".
  - 방해 금지 시간(`UiPrefs.quiet*`, 분 단위, 자정을 넘을 수 있음): 그 시간대에는 같은 알림을 소리 없는 채널(`agent_quiet`, IMPORTANCE_LOW)로 보낸다.
  - 자주 쓰는 문구(`UiPrefs.snippets`, 최대 20개·200자): 터미널 키 바 "문구" 키와 ⋮ 메뉴. 누르면 문구를 입력창에 넣기만 하고 Enter는 보내지 않는다(고치거나 직접 보냄). 알림 칩은 바로 보냄.
  - 권한 요청(0.2.195+, `prompt.permission` + id): 알림 버튼 허용 / 항상 허용(있을 때) / 거부 → `/answer`. 누르면 알림부터 지우고(두 번 못 누름) 보내며, 거부되거나 PC에 못 닿으면 같은 자리에 "답을 보내지 않음" 알림. 터미널·채팅 화면은 빠른 응답 바 자리에 같은 버튼 배너(채팅 화면에서는 "선택지 버튼 표시"가 꺼져 있어도). 공유받은 세션(게스트)에는 안 보임.
  - 입력칸 위 마이크(0.2.232+, `PromptMic`, 보기 전용 게스트 없음): 위치는 화면 글자에서 입력칸을 찾아 정함(`PromptBox`: 위아래 줄 사이의 `❯`/`›` 행, 줄 없는 옛 Codex는 맨 아래 `›` 행. 대화 상자는 아래 줄이 없어 입력칸이 아님). 새 위치가 120ms 유지될 때만 옮기고, 입력칸이 사라지면 800ms 뒤 오른쪽 아래로. 보내기 판단은 `VoiceSend`(단위 테스트): 사용자가 끝낸 확정 결과, 같은 세션, 연결됨, AI 실행 중, 입력칸이 보임일 때만 붙여넣고, 글이 입력칸에 나타난 뒤(최소 150ms, 최대 4초) Enter를 한 번 누름. 안 나타나면 누르지 않음. 셸과 `!` 모드는 글만 넣음. 나머지는 보류(대화 상자, 화면을 닫으면 클립보드). Outbox에는 넣지 않음(나중에 메뉴에 들어갈 수 있음).
  - 챗의 입력칸 위 마이크는 0.2.233~0.2.235에만 있었음(0.2.236에서 뺌). 챗은 입력칸 안의 마이크로 글만 넣음.
  - 보낼 메시지 대기열(0.2.195+, `Outbox`/`OutboxStore`): PC에 연결이 안 될 때 채팅 입력, Git 메모 보내기, 터미널 음성 입력을 버리지 않고 보관(SharedPreferences `outbox`, 바뀔 때마다 저장). 연결이 끊긴 상태면 바로 넣고, 보내다 실패하면 연결 자체가 안 된 경우(모든 주소 connect 실패)만 넣는다(연결 뒤 끊긴 건 도착했을 수 있어 넣지도 다시 보내지도 않음). 키 입력은 넣지 않는다. 상태 대기 중 → 보내는 중 → 보냄 / 실패. 터미널 재연결·세션 목록 새로 고침·Git 화면 복귀 때 PC별로 입력 순서대로, 매번 `GET /api/sessions/{id}`로 같은 세션(id + createdAt)이고 running인지 확인한 뒤 `/input`. 세션이 끝났거나 다른 세션이면 그 세션 몫은 실패. 보내는 중에 앱이 꺼졌으면 재시작 때 실패("도착했는지 알 수 없음")로 두고 다시 보내지 않음. 터미널 ⋮ "보낼 메시지 (n)"에서 취소·복사·지우기.
  - 세션 카드 상태 칩, PC 카드 합계, 터미널 빠른 응답 바(2초마다 `GET /api/sessions/{id}`, ⋮ 메뉴 "선택지 버튼 표시" 토글 `UiPrefs.quickReplies`, 기본 켜짐).

## 15. 예약 작업 (0.2.196+)
- 저장: 데이터 폴더 `schedules.json` `{entries:[{id, name, folder, agent:"claude"|"codex", prompt, kind:"once"|"daily"|"weekdays", at?("yyyy-MM-ddTHH:mm"), time?("HH:mm"), enabled, timeoutMinutes(1~240, 기본 30), createdAt}]}`, 실행 기록 `schedules/<id>/runs.json`(최근 20개) + `schedules/<id>/<runId>.log`(실행별 stdout+stderr, 최대 5MB). 경로에 쓰는 id는 스토어가 만든 hex만(요청 값은 정규식 + 목록 확인).
- 시각: PC 로컬 벽시계(DST 없음). daily = 매일, weekdays = 월~금, once = 그 일시 한 번(지나면 다음 실행 없음).
- 타이머: 15초마다 (지난 틱, 지금] 안에 실행 시각이 있고 2분 이내면 실행. **놓친 예약은 실행하지 않음**: PC가 꺼져 있었거나 절전·서버 중지로 2분 넘게 지난 시각은 건너뛴다(시작 시 몰아서 실행도 없음). 서버가 실행 중에 꺼지면 다음 시작 때 그 실행을 error("끊겼습니다")로 기록.
- 실행: 폴더(세션 열기와 같은 규칙: 있는 절대 경로)에서 `claude -p` / `codex exec -`, 프롬프트는 stdin(명령줄에 사용자 문자열 없음). 권한 관련 플래그 없음 = CLI 기본 권한 모드(승인이 필요한 도구는 거부될 수 있음). 같은 항목이 실행 중이면 그 회차는 건너뜀(로그만), 제한 시간 넘으면 프로세스 트리 종료(timeout). 끝나면 `GET /api/events`에 `{sessionId:"sched-<id>", title:<이름>, state:"done", preview:"완료|실패|시간 초과|오류 (exit N)\n<출력 첫 5줄>"}`를 넣어 폰 완료 알림 경로로 보냄. 폰은 `sched-` 알림을 누르면 예약 작업 화면을 연다(답장·끄기 버튼 없음).
- API(게스트 403, `ShareAccess`에 없음): `GET /api/schedules` → `{entries:[…항목, next, running, last]}`, `POST /api/schedules`, `PUT /api/schedules/{id}`, `DELETE /api/schedules/{id}`(실행 중이면 409), `POST /api/schedules/{id}/run`(실행 중이면 409), `GET /api/schedules/{id}/runs`, `GET /api/schedules/{id}/runs/{runId}/log`(text/plain).
- 폰: 세션 목록 ⋮ "예약 작업" → 목록(다음 실행, 지난 결과, 켜기 스위치), 항목 눌러 지금 실행 / 실행 기록(로그 보기) / 편집 / 삭제, + 로 추가. 폴더는 PC 탐색기의 폴더 고르기 모드(`FileBrowserActivity.pickFolderIntent`).

## 16. 챗 (일반 대화, 0.2.206+)
- 저장: 챗마다 `%USERPROFILE%\PocketShell\chats\<id>\` — `chat.json` `{id, title, engine:"claude"|"codex", created, updated, pinned, sessionId?, model?, messages:[{id, role:"user"|"assistant"|"tool", text, time, status?:"stopped"|"error", files?:["files/a.png"], model?}]}` + `files\`(첨부·결과물). id = `yyyyMMdd-HHmmss-<hex4>`, 요청의 id는 정규식 `^[a-z0-9][a-z0-9-]{0,63}$`만 허용(경로 탈출 불가). 제목이 비어 있으면 첫 질문의 첫 줄 30자(로컬, AI 호출 없음).
- 실행(`ChatRunner`, 챗당 한 번에 하나, 두 번째 보내기는 409): cwd = 챗 폴더, 질문은 stdin(명령줄에 사용자 문자열 없음), 첨부는 질문 뒤에 상대 경로 목록.
  - 모델(0.2.210+, `ChatModels`): 챗마다 `model`(다음 질문부터 적용, 같은 대화 이어감). 허용 목록 밖 값은 CLI에 가지 않음. Claude = Claude Code 별칭 `sonnet`(기본, `model` 없는 옛 챗도 Sonnet)·`opus`·`haiku`·`fable`(`claude --help` "alias for the latest model", 실제 실행으로 확인). Codex = `""`(기본 = config.toml) + Codex 자체 모델 목록 캐시 `%CODEX_HOME|~/.codex%\models_cache.json`의 `visibility:"list"` 항목(파일 바뀌면 다시 읽음, id는 `^[a-z0-9][a-z0-9._-]{0,63}$`만). 답 메시지마다 쓴 모델 id 저장.
  - Claude: `claude -p --input-format stream-json --output-format stream-json --verbose --include-partial-messages --restricted --strict-mcp-config --tools Read,Write,Edit,Glob,Grep,WebSearch,WebFetch,PowerShell --permission-mode manual --permission-prompts host --permission-prompt-tool stdio --add-dir <드라이브>... --model <별칭> [--resume <session_id>]`(다른 모델로 resume해도 대화 유지). `--restricted` = 사용자·프로젝트 설정 파일(허용 규칙·훅·플러그인) 무시 + 파일 도구를 작업 폴더와 `--add-dir`로 제한. 도구 호출마다 호스트가 허용·승인 요청·거부를 정함(§16.2). 이어 묻기는 stream의 `session_id`. 그림 첨부는 Read로 봄.
  - Codex: `codex exec --json --skip-git-repo-check -s workspace-write -c approval_policy=never [-m <모델>] [resume <thread_id>] [-i <그림>]... -`. 명령은 Codex 샌드박스(Windows: CodexSandboxOffline 사용자)에서 실행: 쓰기는 챗 폴더만, 명령 네트워크 없음, 읽기는 제한 없음. 웹 검색은 Codex `web_search` 도구. 사용자 config.toml(모델·MCP)은 그대로 읽음.
- 스트림 해석(`ChatStreamParsers`): Claude `system/init`(session_id), `stream_event` content_block_start/text_delta(글자 단위), `assistant`의 tool_use(도구 한 줄), `result`(is_error). Codex `thread.started`(thread_id), `item.completed`의 agent_message(문단 통째)·command_execution·file_change·web_search·mcp_tool_call, `turn.failed`/`error`. Codex item `error`는 설정 경고라 무시.
- 실시간 전달: 긴 폴링. 실행 중 상태(`ChatRun`)는 바뀔 때마다 `rev`(전역 증가)를 올림. 폰이 닫혀도 실행은 계속되고 끝나면 chat.json에 저장. 멈추기 = 프로세스 트리 종료, 그때까지의 답을 `status:"stopped"`로 저장. 서버 종료로 끊기면 `error`.
- API(게스트 403 — `ShareAccess`에 없음, 로그는 길이만): `GET /api/chats?q=` → `{chats:[{id,title,engine,created,updated,pinned,count,preview,running,waiting}], engines, notices, root}`(q = 제목·대화 내용 검색, 고정 먼저 → 최근 순), `POST /api/chats {engine}`, `GET /api/chats/{id}` → chat.json + `folder` + `live?`, `GET /api/chats/{id}/live?since=<rev>` → `{rev, running, parts:[{role,text}], status, error}`(rev가 같으면 최대 10초 대기), `POST /api/chats/{id}/send {text, files?}`(files = 챗 폴더 안 상대 경로, 밖이면 400), `POST /api/chats/{id}/stop`, `PUT /api/chats/{id} {title?, pinned?, model?}`(model = 그 챗의 `models` id, 아니면 400; 챗 보기에 `model`(지금 모델, Codex 기본은 "")·`models:[{id,name}]` 포함), `DELETE /api/chats/{id}`(실행 중이면 멈춘 뒤 폴더째 삭제), `POST /api/chats/{id}/terminal` → Session(챗 폴더에서 `claude --resume <id> --model <별칭>` / `codex resume <id> [-m <모델>]` 입력).
- 폰: 세션 목록 위쪽 바의 모드 아이콘(0.2.207+, 폴더 아이콘 왼쪽, `</>` = 세션 모드 / 말풍선 = 챗 모드, 누르면 전환, `UiPrefs.mainTab`에 기억, 게스트는 없음. 0.2.206은 `세션 | 챗` 탭). 챗 모드 = 찾기 칸 + 목록(5초마다 갱신, 길게 누르기 메뉴) + FAB 새 챗. 새 챗 엔진 고르기에 권한 한 줄(호스트의 `notices`, 0.2.217 전 호스트면 앱의 옛 문구), 빈 챗 위쪽에도 그 엔진 줄. `AiChatActivity` = 말풍선(답은 Markwon + 한 줄 바꿈 유지(`SoftBreakAddsNewLinePlugin`), 전체 폭 — wrap_content는 목록 들여쓰기만큼 잘림), 도구 줄, 보내기/멈추기, 사진·파일 첨부(`/api/files/upload`로 `files\`), 음성 입력(`VoiceDictation`), 연결 안 될 때 글만 있는 질문은 보낼 메시지(Outbox, source `aichat`)에 넣음. 답 속 링크·경로는 `PcLinks`(터미널과 같은 열기, 상대 경로는 챗 폴더 기준).
- 답 보기(0.2.208+, `ChatRenderer` — 챗 화면과 터미널의 채팅으로 보기가 함께 씀): 답을 `ChatBlocks.split`으로 글 / 펜스 코드 / 파이프 표로 나눠 그림. 글은 Markwon(한 줄 바꿈 유지, 목록은 걸린 들여쓰기), 표는 진짜 표(행 높이 = 내용, 칸 안 여백 10·6dp, 칸 최대 220dp에서 줄바꿈, 머리 행 굵게 + `ink_3` 배경, 1px 격자, 말풍선보다 넓으면 옆으로 스크롤, `<br>`은 줄바꿈), 코드 블록은 `ink_1` 상자 + 언어 이름 + 복사 버튼, D2Coding, 줄바꿈 없이 옆으로 스크롤, 색은 의존성 없는 `CodeHighlight`(키워드·문자열·주석·숫자, 언어 모르면 색 없음). 글·표·코드는 길게 눌러 선택(복사 메뉴), 링크는 그대로 한 번 누르기.
- 글자 크기(sp, 챗 화면은 두 손가락으로 0.8~1.6배 확대·축소, `UiPrefs.chatTextScale`에 기억, 터미널 채팅 보기는 1배): 본문 15, 줄 간격 1.15배, H1 ×1.30 · H2 ×1.18 · H3 ×1.07 · H4~ ×1(모두 굵게, 밑줄 없음), 목록 들여쓰기 18dp · 글머리 5dp, 표 14, 코드 블록 13, 도구 줄 13(`text_muted`, 고정폭 아님), 바닥 줄 12. 덩어리 사이 10dp. 말풍선 안쪽 여백 14·10dp(아래 12dp), 답은 전체 폭·왼쪽 정렬.
- 챗 화면: 이어진 도구 줄은 한 줄로 접음(`도구 6개 사용 ▸`, 하나면 그 줄, 누르면 펼침·접음, 답하는 중 맨 끝 묶음은 `웹 검색 중: …`처럼 지금 도구). 끝난 답 아래 바닥 줄 = 복사 버튼(그 턴의 답 전체 마크다운) + `13:52 · 24초 · Sonnet`(모델 = 그 답 메시지의 `model` 이름, 없으면 생략; PC 저장 시각: 질문 `time` → 마지막 답 `time`, 호스트 변경 없음, 시각 없으면 복사 버튼만) + 멈춤·오류 표시. 맨 아래에 있을 때만 새 글을 따라 내려가고, 위로 올리면 읽던 자리를 지키며 ↓ 버튼(맨 아래로). 위쪽 바 부제 = `Claude · Sonnet`(엔진 · 지금 모델). ⋮ 모델 변경(0.2.210+): 그 챗의 모델 중 하나 고르기(지금 모델 체크), 다음 질문부터. ⋮ 대화 내보내기: 공유(전체 대화 마크다운을 텍스트로 공유 시트) 또는 챗 폴더에 저장(`files/chat-export-<yyyyMMdd-HHmm>.md`, `/api/files/upload`, 덮어쓰지 않음).

### 16.1 클로드 앱처럼 (0.2.216+)
새 필드가 없는 옛 `chat.json`은 그대로 읽힌다.
- 결과 파일: 답이 끝나면 그 턴에 챗 폴더 안에서 새로 생기거나 바뀐 파일을 답 메시지에 `outputs:[{path,size}]`로 저장, 폰은 카드로 보임(열기·다운로드·공유). 그림은 `GET /api/chats/{id}/thumb?path=`(JPEG, 챗 폴더 밖이면 404, 그림이 아니면 415).
- 질문 편집·다시 답변: `POST /api/chats/{id}/redo {messageId, text?, files?}`. 그 질문부터 뒤를 버리고 다시 답한다. Claude는 `--resume <id> --resume-session-at <남길 마지막 답 uuid> --fork-session`이라 버린 턴을 모른다. Codex는 지점에서 갈라지는 기능이 없어 새 세션에 남긴 대화를 첫 입력으로 넣는다. 버리기 전 대화는 `<챗 루트>\_versions\<챗 id>.json`에 둔다(챗 폴더 밖이라 Claude가 읽을 수 없음). `POST /api/chats/{id}/versions/{vid}`로 되돌린다(실행 중이면 409). 이전 버전의 결과 카드는 지금 파일 내용을 연다(파일은 되돌리지 않음).
- 생각 수준: 챗마다 `effort`, 허용 목록 = 챗 보기의 `efforts`. Claude `--effort`, Codex `-c model_reasoning_effort=`. 목록 밖 값은 400.
- 지침·스타일: 모든 챗 지침 `GET/PUT /api/chats/settings {instructions}`, 챗마다 `style`(허용 목록). 글은 명령줄에 넣지 않고 파일로: Claude `--append-system-prompt-file` + `--system-prompt-snapshot off`(이어 묻기에도 바뀐 지침 적용), 파일은 `<챗 루트>\_run\<챗 id>.md`.
- 프로젝트: `POST /api/chat-projects {name}`, `GET/PUT/DELETE /api/chat-projects/{pid}`, 챗은 `project`. 참고 파일은 실행 때 챗 폴더 `_project\`에 복사. Claude는 `--settings` 파일의 `permissions.deny`(`Edit(_project/**)`, `Edit(chat.json)`)로 복사본을 못 고친다. 프로젝트를 지워도 챗은 남는다.
- 새 주소도 모두 게스트 403. id·모델·생각 수준·스타일은 정규식이나 허용 목록으로 검사.
- 폰: "이것으로 챗"(`ChatWith`: PC 파일, 파일 보기 화면, 터미널 최근 출력·선택한 글, PC 화면 한 장, 공유 시트)은 새 챗이나 고른 챗의 `files\`에 복사하고 첨부로 붙이기만 한다. 자동으로 보내지 않는다. 소리로 듣기 = 폰 TTS(`SpeechReader`), 화면을 벗어나면 멈춤. 묻지 않은 빈 챗은 새 챗을 누를 때 다시 쓴다.

### 16.2 PC 파일과 명령 승인 (0.2.217+)
Claude 챗만. 세션(터미널)의 권한·빠른 승인·목록과는 따로다.
- 규칙(`ChatAccess`, 도구 호출마다):
  - 바로: 파일 읽기·만들기·고치기(PC 어디든), 파일 찾기, 내용 검색, 웹 검색·웹 페이지.
  - 승인: 모든 명령(PowerShell). 쓰기 중 나중에 실행되거나 도구 설정이 되는 곳(시작프로그램, Windows·Program Files·`%LOCALAPPDATA%\Programs`, PATH 폴더, PowerShell·셸 프로필, `.git`·`.husky`·`.githooks`·`.vscode`·`.cursor`·`.claude`·`.codex`·`.agents`, `.mcp.json`·`.gitconfig` 등), PocketShell의 데이터·설치 폴더와 다른 챗의 폴더. 읽기·쓰기·검색 중 로그인 정보·키(`.ssh`·`.gnupg`·`.aws`·`.azure`·`.kube`·`.docker`, CLI 로그인 파일, 브라우저 프로필, Windows 자격 증명, `*.pem`·`*.key`·`*.pfx`·`*.kdbx` 등, PocketShell `local.token`). 실제 위치를 알 수 없는 경로(네트워크·장치 경로, `파일:스트림`, 끊긴 링크). Claude Code가 스스로 확인을 요구한 호출.
  - 거부: `_project\`(참고 파일 복사본)와 `chat.json` 쓰기, 목록에 없는 도구.
  - 내용 검색 범위에 이 PC의 로그인 저장소가 들어가면 승인, 그 밖의 폴더에 섞인 키 파일은 검색에서 뺀다(호스트가 `glob`에 `!이름` 추가).
  - 경로는 쓰인 그대로와 실제 위치(`GetFinalPathNameByHandle`: `..`, 정션·링크, 8.3 이름, 대소문자) 둘 다 검사. 상대 경로는 그 호출의 작업 폴더 기준.
- 구현(`ClaudeDialog`): Agent SDK와 같은 stdin/stdout 대화. `initialize`로 PreToolUse 훅을 등록하고 그 응답을 받은 뒤에야 질문을 보냄. 훅 답 = allow / ask / deny, ask는 `can_use_tool`로 돌아와 사용자를 기다림. 검사 중 오류는 거부. `result`가 오면 stdin을 닫아 끝냄.
- 승인 요청(`ChatApproval`)은 `live.approvals[{id, kind, text, folder, detail, reason, expires}]`. `text` = 명령 전체나 경로, `folder` = 실제 작업 폴더, `detail` = 쓸 내용. 제어 문자·보이지 않는 문자는 `[U+202E]`로 드러냄. `POST /api/chats/{id}/approval {id, approve}`(게스트 403): 기다리는 바로 그 요청에만 적용, 이미 답했거나 시간 지난 요청은 409. 30분 동안 답이 없으면 거절. 멈추기·챗 삭제·서버 종료는 요청도 취소. "항상 허용"은 없음.
- 알림: `chat-<id>`의 `waiting` 이벤트. 300자·7줄 안에 전체가 들어갈 때만 승인·거절 버튼이 있고, 길면 챗을 열어 확인.
- 폰 카드(`ChatApprovalCard`): 글을 끝까지 봐야 승인 버튼이 켜지고, 새 요청으로 바뀐 뒤 0.7초는 눌리지 않음(연달아 누르기 방지). 챗 목록에는 "승인 대기".
- 고치기 전 복사본: 챗 폴더 밖 파일은 답마다 처음 바꾸기 전에 `<챗 루트>\_backup\<챗 id>\`에 복사(챗을 지우면 함께 지움). 200MB를 넘거나 복사하지 못하면 승인을 받음. 명령이 바꾼 파일은 복사본이 없음.
- 결과 파일: 챗 폴더 밖에서 바뀐 파일은 `outputs`에 절대 경로로 들어감(명령이 바꾼 파일은 제외).
- 남는 틈: 웹 페이지 읽기는 승인이 없어서, 읽은 내용이 주소에 실려 나갈 수 있음. `.env` 같은 일반 이름의 비밀 파일은 바로 읽힘. 나중에 사용자가 직접 실행할 스크립트도 바로 고칠 수 있음. 승인한 명령은 사용자 계정으로 할 수 있는 모든 일을 함.
- Codex는 0.2.216과 같음(쓰기는 챗 폴더만). `codex exec`에는 승인을 폰으로 넘기는 길이 없고, 파일 작업도 셸 명령이라 "파일은 바로, 명령은 승인"으로 나눌 수 없음.

### 16.3 첨부와 보내기 (0.2.220+)
- 쓰던 질문(`ChatDraft`, PC·챗마다 하나)은 화면이 아니라 앱이 가진다: 글, 첨부, 보내는 중인 질문. `files/chat_drafts/<pc>_<chat>/draft.json`에 저장하고, 사진은 복사본을 옆에 둔다(미리보기·다시 올리기용, 보내거나 빼면 지움, 60일 지난 것은 정리).
- 고른 사진·촬영·파일·PC 파일은 바로 올리기 시작하지만, 질문은 **보내기를 눌렀을 때만** 나간다. 남아 있는 첨부 전부와 입력칸의 글이 한 메시지다(글 없이도 됨, 10개까지). 끊긴 올리기는 두 번 더 시도한 뒤 실패로 보고, 실패한 첨부가 있으면 보내기를 막는다(다시 / ×).
- 올리는 중에 보내기를 누르면(`waiting`) 다 올라간 뒤 한 번 나간다. 그 전에 글을 고치거나, 첨부를 더하거나 빼거나, 하나라도 실패하거나, 안내 줄을 눌러 취소하면 누른 것은 없던 일이 되고 질문은 입력칸에 남는다. 화면을 나가도 기다리지만, 앱이 끝나면 저장하지 않으므로 다시 열 때는 그냥 쓰던 질문이다.
- 다 올라가 나가기 시작한 질문(`Outgoing`)만 앱을 다시 시작해도 이어진다(`ChatDrafts.resume`). 답을 만드는 중(409)이면 끝날 때까지, 연결이 없으면 연결될 때까지 다시 시도한다. PC에 갔을 리 없는 동안은 취소하거나 첨부를 뺄 수 있고, 갔을 수도 있으면(`unsure`) 막는다. 다른 거절이면 글과 첨부를 돌려놓는다. 답하는 동안 보내기 버튼은 멈추기라서, 그동안 쓴 글과 첨부는 입력칸에서 기다린다.
- 뺀 첨부: 이 질문을 위해 올린 파일(`DraftFile.own`)이면 PC의 챗 폴더에서도 휴지통으로 보낸다(AI가 폴더에서 보지 않게). 원래 챗 폴더에 있던 파일, 편집 중인 질문의 첨부, "이것으로 챗"의 PC 파일은 그대로 둔다. 연결이 없어 지우지 못하면 PC에 남는다.
- 중복 방지: `POST /api/chats/{id}/send`의 `key`(폰이 만든 id, 64자까지)를 질문에 저장하고, 같은 key가 다시 오면 200만 답하고 묻지 않는다. key를 모르는 옛 호스트에는 다시 보내기 전에 챗의 마지막 질문이 같은 글·첨부인지 본다.
- 글 없이 온 첨부는 프롬프트에 "열어 보고 짧게 쓸모 있는 답을 할 것"을 붙인다(`ChatRunner.Prompt`). 저장된 질문의 글은 빈 채로 둔다.

## 17. 최근 정리와 폴더 삭제 (0.2.224+)
### 17.1 최근 목록
- `/api/sessions`에서 빼는 것(`KeepListed`, 저장된 기록은 그대로):
  - AI가 한 번도 돌지 않은 PC 창. 실행 중이어도 뺀다. AI가 시작되면 10초 안에 나타나고, 그 뒤로는 최근에 남는다(`Entry.AiSeen`). 폰에서 만든 세션은 해당 없음.
  - 사용자 프로필 폴더(바탕 화면이 OneDrive 등으로 옮겨졌으면 그곳도) 안의 지난 기록. 8.3 이름은 긴 이름으로 바꿔 비교(`RecentFilter.InProfile`).
  - 정리한 기록, 폴더가 없어진 기록. 연결되지 않은 드라이브·네트워크 폴더는 없어진 것으로 보지 않는다.
  - 실행 중인 세션과 즐겨찾기 폴더는 위 조건과 상관없이 남는다(AI 없는 PC 창 제외).
- `?all=1`(폰 ⋮ "숨긴 항목 보기", 기본 꺼짐)은 처음 두 가지만 다시 보여 준다. 응답의 `recentClean:true`로 폰이 이 기능을 안다. 없으면 폰은 정리 기능을 보이지 않는다.
- 정리 = 그 폴더의 지난 기록 id를 `hidden-recents.json`에 적는 것뿐이다. 폴더를 다시 쓰면 새 기록이 생겨 다시 나타난다. 폴더와 AI 대화는 그대로다. 즐겨찾기·실행 중인 폴더는 정리하지 않는다.
- `POST /api/recents/check {ids}` → `{items:[{id,name,cwd,reason,folder}],unknown}`. `reason` = 정리할 수 없는 이유. `folder` = PocketShell이 만든 폴더일 때만 `{path,reason,files,bytes,complete,git}`.
- `POST /api/recents/clean {ids, recycle:[{id,path}]}` → `{cleaned:[{id,folder,records}],recycled,failed:[{id,name,error}]}`. 폴더를 못 옮기면 그 줄도 목록에 남는다. `POST /api/recents/restore {ids}`에 `records`를 주면 목록으로 되돌린다.
- 여러 개를 정리할 때 폴더까지 옮길 수 있는 것은 PocketShell이 만든 폴더뿐이다. `created-folders.json`에 새 프로젝트와 파일 탐색기의 새 폴더를, 실제로 새로 생겼을 때만 볼륨 번호·파일 id·생성 시각과 함께 적는다. 이전 버전에서 만든 폴더는 추측하지 않는다.

### 17.2 폴더 하나 삭제
- `POST /api/folders/check {cwd}` → `{path, reason}` 또는 `{path, files, bytes, complete, repo, git, conversations}`. `POST /api/folders/delete {cwd}` → 204, 거절은 409 + 이유. 목록(세션·지난 기록·즐겨찾기)에 있는 폴더만 받는다.
- 거절(`FolderCleanup.WhyNot`): 드라이브, 네트워크 폴더, 링크 폴더와 링크·대체 드라이브를 거친 경로, 프로필·바탕 화면·문서 같은 기본 폴더와 그 상위, Windows·Program Files·ProgramData·AppData(임시 폴더 안은 허용)·프로필의 점 폴더, PocketShell의 데이터·설치·챗 폴더, 프로젝트 루트, 안에 다른 프로젝트가 있는 폴더(같은 git 체크아웃의 하위 폴더는 제외), 실행 중인 세션·PC 창이나 예약 작업이 쓰는 폴더, 연결된 worktree와 그 원본 저장소.
- 옮기기(`SafeRecycle`): 휴지통으로만. 휴지통이 꺼졌거나 용량보다 크거나 사용 중인 파일이 있으면 거절하고, 셸이 완전 삭제로 바꾸려 하면 중단한다. 확인부터 옮기기 직전까지 같은 폴더인지 파일 id로 다시 본다.
- 옮긴 뒤 그 폴더의 Claude·Codex 대화도 휴지통으로(10절 `AgentHistory`), 지난 기록은 목록에서, 즐겨찾기에서도 뺀다.
- 폰: 항목 메뉴의 "세션과 폴더 삭제"는 폴더가 있는 모든 항목에 있고(PC 창 제외), 지울 수 없으면 이유를 보여 준다.

## 18. 압축과 압축 풀기
- 도구: ZIP은 .NET `System.IO.Compression`, TAR·TAR.GZ는 `System.Formats.Tar`+`GZipStream`, 7z·RAR은 Windows의 `System32\tar.exe`(전체 경로만, PATH의 tar는 안 씀). 추가 라이브러리·동봉 도구 없음. 코드 `Pkshell.Core/Files/Archives`, 라우트 `HostServer.Archives.cs`.
- `tar.exe`는 변환기로만 쓴다: 만들 때는 호스트가 쓴 pax TAR을 표준 입력으로 받아 7z를 표준 출력으로(`-cf - --format 7zip @-`), 풀 때는 `@<압축 파일>`을 pax TAR로 표준 출력에. 파일 목록·출력 경로를 넘기지 않으므로 항목 이름이 옵션이 될 수 없고 디스크에 직접 쓰지 않는다. 이름 검사·쓰기·한도는 모두 호스트가 한다. 7z·RAR 서명으로 시작하는 파일만 넘긴다(libarchive의 mtree 형식은 PC의 다른 파일을 내용으로 가리킬 수 있음).
- PC마다 다른 기능: 첫 요청 때 한 번 임시 폴더에서 7z 만들기·읽기, 내장 RAR 5 표본 읽기를 해 보고 되는 것만 알린다. 7z 압축 수준은 1(글 256 MB 기준 기본값보다 약 10배 빠르고 11% 큼).
- 형식은 확장자가 아니라 첫 바이트로 판단.

### 18.1 API (게스트 불가: ShareAccess 목록 밖)
- `GET /api/archive` → `{create:["zip","7z","tar.gz"], extract:[".zip",".tar",".tar.gz",".tgz",".7z",".rar"]}`(되는 것만). 404면 구버전 호스트: 폰은 기능을 숨긴다.
- `GET /api/archive/list?path=` → `{path, format, files, folders, size, packedSize, entries:[{name, dir, size}](앞 3,000개), more, partial, problem}`. TAR.GZ는 목차가 없어 다 읽어야 하므로 20초에서 멈추고 `partial`. `problem` = 풀지 않을 이유. 열 수 없으면 422 `{error, code}`.
- `POST /api/archive/compress {paths, dest, name, format}`, `POST /api/archive/extract {path, dest, conflict?}` → 작업. `conflict`가 없으면 dest 안의 새 폴더(이름 = 압축 파일 이름, 안에 폴더 하나뿐이면 그 폴더), `rename`·`skip`·`overwrite`면 dest에 바로.
- `GET /api/archive/jobs` → 그 기기가 시작한 작업 `{id, kind, name, dir, state:queued|running|done|failed|cancelled, phase:preparing|working|finishing, done, total, items, result, error, code, notes(앞 200개), noteCount}`. `DELETE /api/archive/jobs/{id}`: 진행 중이면 취소, 끝났으면 목록에서 뺀다(폰이 결과를 보여 준 뒤).
- 작업(`ArchiveJobs`)은 폰 연결과 무관. 동시에 2개, 나머지는 대기(최대 20개). 끝난 작업은 폰이 보여 줄 때까지 24시간 보관. 목록은 `archive-jobs.json`에 두어 호스트를 다시 시작해도 남고, 그때 진행 중이던 작업은 `failed` + `code "interrupted"`로 바뀌어 새 호스트가 알린다(강제 업데이트로 멈춘 작업도 같음). 남은 조각 정리는 포트를 잡은 뒤에만: 실수로 띄운 두 번째 호스트가 실행 중인 작업을 건드리지 않게. 진행 = 읽은(압축)·쓴(풀기) 바이트, TAR·TAR.GZ 풀기는 압축 파일에서 읽은 위치.
- 10초 넘게 걸린 작업의 끝은 `/api/events`에 `sessionId "arc-<id>"`, 요청에 `archives=1`이 있고 시작한 기기일 때만. 실패·중단이면 `failed: true`(알림 제목 "작업 실패").
- 업데이트: 작업 중이면 실행 중 세션처럼 기다리거나 거절(409)하고, 강제면 작업을 취소하고 정리한 뒤 교체한다.

### 18.2 쓰기와 안전 규칙
- 결과 폴더 안의 `.psh-<guid>.part` 폴더에 쓰고, 다 읽고 검사한 뒤 이름을 바꿔 옮긴다. 이름이 있으면 " (2)". 취소·실패·호스트 종료 때 이 폴더만 지운다. 폴더 경로를 데이터 폴더의 `archive-staging.txt`에 적어 두고, 강제 종료로 남은 것은 다음 시작 때 지운다. 원본은 읽기만 한다.
- 압축 파일 전체를 거절(`unsafe`): 절대 경로, `..`, 드라이브·UNC·`:`(ADS), Windows 예약 이름, 밖을 가리키는 링크, 128단계보다 깊은 폴더, 100만 개 초과. 링크는 만들지 않는다: 안쪽 심볼릭 링크는 빼고 알림, 하드 링크는 복사. Windows가 못 쓰는 글자와 끝의 점·공백은 `_`, 대소문자만 다르거나 겹치는 이름은 " (2)"로 바꾸고 알림.
- 용량: 목록 크기와 빈 공간을 먼저 비교하고, 쓰는 동안 32 MB마다 다시 본다. 드라이브의 5%(최대 1 GB)는 남긴다. 목록보다 많이 나오면 중단. TAR 이름 기록이 1 MB를 넘으면 거절(메모리).
- ZIP은 CRC-32를 직접 비교한다(.NET 8은 하지 않음). 7z·RAR은 tar.exe 종료 코드, TAR.GZ는 끝까지 읽어 확인. 끝 표시 없는 TAR은 알림.
- UTF-8 표시가 없는 ZIP 이름: 올바른 UTF-8이면 UTF-8, 아니면 CP949.
- 기존 폴더에 풀 때 그 안의 링크 폴더는 따라 쓰지 않는다.
- 압축: 정션·심볼릭 링크 제외, 잠긴 파일 제외 — 둘 다 결과에 이름을 알린다. 읽는 도중 오류는 전체 실패. 빈 폴더 유지.
- 인터넷에서 받은 표시(Zone.Identifier 3·4)는 푼 파일에도 붙인다.
- 한계: 암호, 분할 압축, TAR.XZ·BZ2·ZST는 지원하지 않음. 7z·RAR 안에 PC의 ANSI 코드 페이지에 없는 글자(한국어 Windows에서 이모지)가 있으면 tar.exe가 멈추므로 이유를 알리고 거절하고, 압축은 ZIP을 권한다. 7z 목록은 악센트 글자가 비슷한 글자로 보일 수 있다(푼 이름은 정확함).

### 18.3 폰
- 탐색기: 선택 모드 ⋮와 항목 메뉴의 "압축"(이름·형식), 압축 파일을 누르면 `ArchiveActivity`(목록, 압축 풀기, 다운로드, ⋮ 다른 앱으로 열기). 터미널·챗의 압축 파일 경로를 눌러도 같은 화면이 열리고(`PcLinks`), 풀기를 시작하면 그 폴더의 PC 탐색기로 간다. PC가 기능이 없거나 못 읽는 형식이면 전처럼 파일 보기의 "다른 앱으로 열기". 진행은 탐색기 아래 `ArchiveJobsBar`(줄마다 취소, 최대 3줄), 화면을 떠났다 돌아오면 끝난 결과를 보여 준다. 빠지거나 바뀐 항목은 대화상자.
- 알림을 누르면 PC 탐색기가 결과 폴더에서 열린다. 탐색기가 보이는 동안은 알림 없음.
- 확인: `ArchiveTests`, `ArchivesTest`, 개발 호스트에 `qa/archive_check.py <포트> <데이터 폴더> <빈 작업 폴더> [MB] [파일 수]`.

## 19. PC 화면 조작: 손동작·키보드·클립보드 (0.2.238+)
크롬 원격 데스크톱처럼 설명 없이 쓰는 것이 목표. 스트림과 입력 메시지의 기본은 3절의 PC 화면 항목. 조작이 허용된 PC면 화면을 열 때 조작도 켜짐(`보기만 하기`를 고르면 다음에도 보기만).

### 19.1 우선순위
1. 손가락으로 마우스의 모든 것: 왼쪽·오른쪽·가운데·두 번 클릭, 끌기, 스크롤, 확대.
2. 입력칸을 누르면 키보드가 나오고, 입력하는 줄이 키보드 위에 보임. 한글은 조합되는 대로 PC에 나타남.
3. 키보드에 없는 키(Esc, Ctrl 조합, F1~F12)와 자주 쓰는 단축키.
4. 클립보드 양방향(글만).
5. 작은 화면: 가로에서 위아래 줄이 숨고, 모니터마다 확대 위치를 기억하고, 돌려도 글자 크기를 지키고, 끊기면 다시 연결.

### 19.2 손동작 (`core/RemoteGestures.kt`, 화면은 `ui/ScreenActivity.kt`)
| 손동작 | 터치 모드(기본) | 트랙패드 모드 |
|---|---|---|
| 탭 | 그 자리 클릭 | 포인터 자리 클릭 |
| 두 번 탭 | 더블클릭(450ms 안의 둘째 탭은 첫 자리로 붙임) | 더블클릭 |
| 두 손가락 탭 | 오른쪽 클릭(손가락 가운데) | 오른쪽 클릭 |
| 세 손가락 탭 | 가운데 클릭 | 가운데 클릭 |
| 길게 눌렀다 떼기(450ms, 진동) | 오른쪽 클릭 | 오른쪽 클릭 |
| 길게 누른 채 끌기 | 끌기(가장자리에서 화면이 따라 이동) | 끌기 |
| 한 손가락 밀기 | 확대했으면 화면 이동, 아니면 스크롤 | 포인터 이동(속도에 따라 0.7~2.4배, 화면이 따라감) |
| 두 손가락 밀기 | 스크롤(가로·세로 고정, 관성) | 스크롤 |
| 벌리기·오므리기 | 확대·축소와 이동 | 확대·축소와 이동 |

보기만 할 때는 밀기 = 이동, 벌리기 = 확대. 끌기 중 둘째 손가락이 닿으면 그 자리에서 놓음. 포인터는 폰이 바로 그리고 PC가 뒤따름. PC가 포인터를 숨기면(입력 중 등) 마지막 자리를 지키고, 다른 모니터로 바꾸면 보이는 곳의 가운데에서 시작.

### 19.3 키보드와 키 줄
- 입력칸 감지가 true면 키보드를 열고, `caret`/`field`로 입력하는 줄을 키보드 위로 옮김. 포커스가 떠나면 자동으로 연 것만 닫음.
- 키보드는 클릭이나 끌기를 마쳤을 때만 저절로 열림. 키·단축키 뒤에 온 `focus`로는 열지 않음.
- 키보드가 열려도 확대율은 그대로 두고 그림만 옮김(자동 확대는 0.2.238에 넣었다가 0.2.244에서 뺌). 키보드가 닫히면 열기 전 자리로. 그사이 사용자가 옮기거나 확대·축소했으면 그 자리에 둠.
- 두 번 탭의 둘째는 첫 탭의 PC 좌표를 씀(그사이 키보드 때문에 그림이 옮겨져도 같은 자리).
- `ImeBridge`: 확정된 앞부분은 바로 보내고 조합 중인 마지막 한글 음절만 기다림(0.7초 뒤에는 그대로 보냄). 고쳐진 글자는 Backspace로 지우고 다시 보냄.
- 키 줄: `⌨ 단축키 Esc Tab Ctrl Alt Shift Win ← ↑ ↓ → 한/영 Enter Del Home End PgUp PgDn F1~F12`. 수정 키는 탭 = 한 번, 두 번 탭 = 고정(밑줄), Win 두 번 = 시작 메뉴. 방향키·Del·PgUp·PgDn은 누르고 있으면 반복. 켜진 Ctrl·Shift·Alt는 클릭과 스크롤에도 붙음.
- 단축키: 복사, 붙여넣기, 잘라내기, 실행 취소, 모두 선택, 저장, 창 전환, 바탕 화면, 창 닫기, 작업 관리자, 화면 캡처.

### 19.4 추가된 메시지 (모두 덧붙임, 옛 앱·옛 호스트와 함께 동작)
- `control` 상태에 `features`: `mouseMods`, `alive`, `caret`, `clipboard`. 없으면 폰이 그 기능을 숨기거나 쓰지 않음.
- `mouse` click·wheel에 `mods`. down에 `alive:true`면 3초 동안 아무 메시지도 없을 때 호스트가 버튼을 뗌(끊긴 연결에 눌린 채 남지 않게).
- `focus`에 `caret`·`field`([x,y,폭,높이] 0..1), 뒤이어 `caret` 메시지. 내용은 읽지 않음.
- `{"type":"clip","action":"set",text}` = PC 클립보드에 넣고 Ctrl+V, `"get"` → `{"type":"clip",text,truncated,error}`. 10만 자까지, 메뉴에서 누를 때만. 글자는 로그에 남기지 않음.
- 속도 제한은 이동·휠과 클릭·키·글자를 따로 셈(각 초당 120): 이동이 많아도 클릭이 버려지지 않음.
- 지연: 인코더가 일하는 동안 2ms마다 확인하고, 보는 사람이 있는 동안만 타이머를 1ms로(`timeBeginPeriod`; 기본 15.6ms면 짧은 대기도 그만큼 늘어남).
- 권한은 그대로: 조작 중인 기기만, 공유 게스트는 화면 자체가 403.

### 19.5 시험 빌드
`-p:RemoteTest=true`(Debug만, Release는 컴파일 오류)면 입력은 기록만, 클립보드는 가짜, 화면은 그려 낸 바탕 화면(`Server/RemoteTest.cs`, `SyntheticDesktop.cs`). 포트 7380이거나 `--home`이 없으면 시작하지 않음. 실제 입력은 이 빌드로 확인되지 않음.

실기기 손동작은 `ScreenTouchDriver`(androidTest, `-PtestApp=<이름>`으로 만든 따로 설치하는 앱에서만 동작). 조작이 저절로 켜지므로 시험 앱·배포 앱 모두 시험 중에는 실제 PC의 PC 화면을 열지 않음.

움직이는 그림(`scene:scroll|burst|video|still`을 클립보드 글로 보냄)과 캡처 시각 기준(`screen: clock`)은 지연을 재는 데만 씀.

### 19.6 넣지 않은 것
- Ctrl+Alt+Del, 잠금 화면·UAC 조작: LocalSystem 서비스가 필요.
- 세 손가락 밀기, 수정 키를 누른 채 끌기, 파일 전송(PC 탐색기가 함), 화면 가리기.
- TailRemote를 넣거나 가져다 쓰기: AGPL-3.0이라 합친 앱에도 그 조건이 걸리고, C++ WebRTC/UDP 구성이라 포트·페어링·방화벽 규칙이 따로 필요하고, 잠금 화면 조작에는 서비스가 필요. 공개된 기능 목록만 참고하고 코드는 보지 않음. 지금 구조(같은 포트의 TLS WebSocket, 같은 페어링)를 유지.

### 19.7 연결에 맞추는 화면 (`Screen/StreamPacer.cs`, 0.2.243+)
- 폰이 `ack=1&maxfps=&maxkbps=`로 접속하고 프레임마다 `{"type":"ack","ts":<프레임 시각>[,"q":<디코더에 밀린 수>]}`. `ts`까지의 프레임을 모두 받았다는 뜻. 옛 호스트는 `fps`·`kbps`만 읽고 모르는 메시지는 무시. 옛 폰은 `ack`가 없어 전처럼 고정값.
- 보내기: 가는 중인 바이트가 (왕복 시간 + 60ms) 분량보다 적을 때만 새로 인코딩. 큐에 옛 프레임이 쌓이지 않고 다음 프레임은 항상 가장 새 화면. 프레임을 버리지 않으므로 키 프레임을 다시 보낼 일도 없음.
- 연결 속도 = 최근 0.5초에 도착한 바이트 / 그 프레임들이 회선을 차지한 시간(앞 프레임이 도착한 때 또는 회선에 닿은 때부터). 적게 보내도, 큰 그림 하나 뒤에도 맞음.
- 비트레이트: 기다림이 60ms를 넘고 속도가 모자라면 바로 속도의 90%로(한 번에 최소 35%까지). 올릴 때는 0.5초마다 5~25%, 회선을 실제로 쓰고 있고 여유가 있을 때만. 3Mbps에서 시작, 0.3Mbps까지.
- 왕복 시간은 빈 회선에 보낸 것으로만 잼: 접속 직후 `{"type":"ping","ts":0}`, 그 뒤 10초 동안 기회가 없었거나 낮춰도 기다림이 줄지 않으면(망이 바뀜) 한 번 비우고 다시 잼. 3초 동안 응답이 없으면 잃은 것으로 보고 계속.
- fps: 6Mbps 이상이면 60(5 아래로 가면 30), 1Mbps 아래면 15. 폰의 디코더가 밀리면 10초 동안 30(다시 밀릴 때마다 두 배, 10분까지), 소프트웨어 인코더면 항상 30까지.
- 인코더는 시각이 아니라 설정한 fps로 비트를 나눔(측정): 실제 fps에 맞춰 비트레이트를 곱해 넣음. 바꾸는 것은 `CODECAPI_AVEncCommonMeanBitRate`로 도중에 됨.
- 인코더 버퍼 200kbit(여는 때만 먹음): 멈춰 있던 화면이 통째로 바뀔 때의 첫 그림이 1.1MB에서 약 150KB로(측정). NVIDIA MFT는 연 뒤의 버퍼 크기와 `AVEncVideoMinQP`를 S_OK로 받고도 무시함.
- 멈춘 화면: 마지막 변화 뒤 0.125초부터 같은 그림을 두 배 비트레이트로 다시 보내 선명하게. 600바이트 아래가 30번 이어지거나 500KB를 더하면 끝(1Mbps까지인 종량제 망·데이터 절약은 두 배 없이 62KB까지). 그 뒤 5초에 한 번.
- 화질 선택: 자동 = 폰 해상도, 60fps, 12Mbps까지(종량제 망은 전과 같이 1280, 15fps, 1Mbps) / 선명 = 2560, 60fps, 20Mbps까지 / 데이터 절약 = 1280, 15fps, 1Mbps까지. 화질 창 제목에 지금 쓰는 양(MB/분, 최근 5초).
- 여러 폰이 함께 보면 가장 나중에 들어온 폰의 연결에 맞춤. 나머지는 시청자별 큐 규칙. 그 폰이 나가면 남은 폰의 설정으로 돌아감.
- HEVC는 넣지 않음: 같은 비트레이트에서 High보다 3Mbps에서 2.5dB 좋지만 1.5Mbps에서는 차이 없음(글 스크롤, NVIDIA). 느린 연결에 도움이 안 되고 협상·NAL 처리·폰 디코더 대비가 늘어남.

## 20. 관리자 터미널 (0.2.240+)

새 세션 창의 "관리자 권한으로 열기". PC에서 한 번 켜고(UAC 1회) 폰마다 한 번 승인하면(UAC 1회), 그 뒤로는 PC 앞에 사람이 없어도 폰의 지문·화면 잠금 확인만으로 열림.

### 20.1 구성
- `psh serve`는 계속 일반 권한이고 사용자가 고칠 수 있는 폴더에서 돌아감. 그래서 **믿지 않는 중계자**로 봄.
- 브로커 `psh-admin.exe`(Native AOT, `host/src/Pkshell.Admin`)는 `%ProgramFiles%\PocketShellAdmin`에 설치(관리자만 쓰기, 소유자·ACL·링크 검사). 같은 폴더에 `config.json`, `devices.json`(승인한 폰의 공개키), `admin.log`.
- 작업 스케줄러 "PocketShell Admin": 요청할 때만 실행, 가장 높은 권한, 이 사용자가 로그인해 있을 때만. 호스트가 필요할 때 시작하고, 5분 동안 쓰지 않으면 브로커가 끝남.
- 호스트와 브로커는 이름 있는 파이프 `PocketShell.Admin.<SID>`로 통신. 소유자가 관리자 그룹인지 확인해 가짜 파이프를 거름.

### 20.2 켜기, 승인, 끄기 (트레이 > 설정 > 관리자 터미널 허용)
- 켜기: 트레이가 배포 때 새긴 SHA-256으로 파일을 확인하고 연 채로, Windows의 `cmd.exe`를 UAC로 실행. cmd가 파일을 Program Files로 복사하고 **거기서 다시** SHA-256을 확인한 뒤 그 사본만 실행. 사용자 폴더의 프로그램은 어떤 단계에서도 상승하지 않음.
- 승인: 폰이 만든 공개키를 `psh-admin approve`가 UAC로 받아 확인 코드(공개키 SHA-256 앞 8바이트)를 보여 주고 물음. 폰의 코드와 같을 때만 "예".
- 끄기: 작업, 키, 폴더를 지움(UAC). 프로그램 제거도 같은 명령을 실행.
- 기기 해제(트레이·폰의 연결된 기기, `psh revoke`)는 그 기기의 관리자 세션을 끝내고 브로커의 키도 지움.

### 20.3 열기
1. 폰이 브로커의 1회용 번호(nonce, 만료 있음)를 받음.
2. 폰의 Android Keystore 키(꺼낼 수 없음, 서명마다 지문·화면 잠금)로 번호, 기기, 셸, 폴더, 만료, 이번 세션용 공개키에 서명.
3. 브로커가 서명, 만료, 재사용, 등록 여부를 확인하고 셸을 시작.
4. ECDH(P-256)와 HKDF로 입력 키를 만들어, 친 내용은 프레임마다 HMAC과 번호를 붙여 보냄(`AdminInput`, `AdminSealer`). 호스트는 입력을 만들거나 바꾸거나 다시 보낼 수 없음.
- 기기 토큰만으로는, 또는 PC의 다른 프로그램만으로는 열거나 입력할 수 없음.
- 입력 키는 앱 메모리에만 있음. 앱이 다시 시작되면 다시 확인(attach)해야 입력할 수 있고, 그 전에는 보기만 함.
- 앱은 관리자 세션에서 출력 속 질의에 대한 자동 응답을 보내지 않음(출력에 섞은 글자가 입력으로 되돌아오는 길). 이미지 붙이기도 없음(PC가 알려 준 경로를 치게 됨).

### 20.4 세션
- 셸은 Windows PowerShell 5.1과 cmd만. PowerShell 7은 문서 폴더의 모듈을 항상 먼저 읽어서 제외. 프로필과 AutoRun은 읽지 않음. 환경 변수는 시스템 값으로 새로 만듦(사용자 PATH 없음).
- 연 폰만 연결하고 입력함. 다른 폰, 웹, PC, 공유 손님은 403이고 목록에서 보거나 끝내기만 됨. 챗, 질문, 답하기, 공유, 예약, 전송 대기 입력도 403(`AdminSessionGuard`).
- 출력은 파일로 남기지 않음(메모리만). 끝나면 기록도 없음. `admin.log`에는 연 기기, 셸, 폴더, 끝난 이유만 남고 친 내용은 없음.
- 15분 동안 입력과 출력이 없거나 2시간 동안 입력이 없으면 닫힘(1분 전 안내). 동시에 4개까지.
- 호스트가 다시 시작되거나 업데이트되면 끝남. 이어받게 하려면 검사를 약하게 해야 해서 넣지 않음. 업데이트 전에 실행 중인 세션 경고에 "관리자:"로 나옴.
- `psh update`는 브로커를 바꾸지 않음. 브로커 프로토콜(`AdminProtocol.Version`, `MinVersion`)이 오르면 앱과 트레이가 한 번 승인하라고 알림. 브로커의 보안 수정도 이 번호를 올려서 내보냄.

### 20.5 남는 위험
- 내 계정으로 실행되는 나쁜 프로그램은 일반 권한인 호스트를 바꿀 수 있음. 그러면 열려 있는 관리자 세션의 화면을 읽거나, 가짜 화면을 보여 주어 명령을 치게 하거나, 연결을 끊어 친 내용의 끝을 잃게 하거나, 사용자가 지문을 댄 바로 그 열기 요청을 가로챌 수 있음. 사용자가 폰에서 확인하지 않은 때에 여는 것은 막힘.
- 켜기와 승인은 그 순간의 트레이를 믿음(실행 파일에 코드 서명 없음). 나쁜 프로그램이 가짜 창으로 UAC "예"를 유도하는 일은 다른 프로그램 설치와 같은 위험.
- 폰의 잠금을 풀 수 있는 사람은 관리자 터미널도 열 수 있음. 새 지문을 등록해도 키는 그대로임(화면 잠금으로도 확인하는 키라서). 화면 잠금을 없애면 키가 지워져 다시 등록해야 함.
- 훔친 기기 토큰으로는 열거나 입력할 수 없지만, 열려 있는 세션의 화면은 볼 수 있음.

### 20.6 시험 빌드
`-p:AdminTest=true`(Debug만, Release는 빌드 오류, `release.ps1`도 문자열 검사)면 `PKSHELL_ADMIN_TEST_DIR` 폴더에서 권한 상승 없이 동작. 실제 UAC, 작업 등록, Program Files ACL은 이 빌드로 확인되지 않음.

## 21. AI 답변 속 명령과 여러 줄 붙여넣기 (0.2.242+)

### 21.1 API
- `GET /api/sessions/{id}/code?since=<cursor>` → `{status:"ok", cursor, same, code:[{text, block, lang}]}` 또는 `{status:"none"|"unknown", reason}`. 최근 답변의 인라인 코드와 코드 블록 원문(`AgentCode`), 최신 답변부터. 최대 400개, 합계 20만 자, 하나 8000자. 게스트는 `/chat`과 같은 내용이라 GET만 허용.
- `POST /api/sessions/{id}/run` body `{command, shell:"powershell"|"cmd"|"bash", cols?, rows?}` → 새 세션 JSON. 그 세션의 폴더에서 실행하고 프롬프트를 남김. 보이지 않는 글자·빈 명령 400, 8000자 초과 413, Git Bash 없음 409, 게스트·관리자 세션 403. 이전 호스트는 빈 404. 폰은 다시 보내지 않음(`once`).
- 명령은 명령줄에 끼워 넣지 않음(`CommandRun`): PowerShell은 환경 변수 `PKSHELL_RUN_COMMAND` + `Invoke-Expression`, Git Bash는 환경 변수 + `eval`, cmd는 열린 셸에 입력.

### 21.2 누르기
- 대상: AI CLI(claude, codex)가 도는 세션. `ScreenCode.find`가 누른 칸의 명령을 찾음. 1) 공백과 보이지 않는 글자를 뺀 비교로 답변 원문과 한 가지로만 맞으면 원문. 2) 아니면 같은 색 구간이나 문단을 줄 배치로 합치고 "줄을 합친 결과, 확인 필요" 표시.
- `Commands.shellOf`가 명령으로 보지 않는 말(`IMAGE_NAME`, 경로, 파일 이름, URL)은 메뉴 없이 전과 같음. 셸도 여기서 정하고 시트에서 바꿀 수 있음.
- `CommandSheet`: 명령 전체를 고칠 수 있게 보임. 보이지 않는 글자(제어, 양방향, 폭 0)는 빼고 개수를 알림. 고친 글에 있으면 빼고 다시 누르게 함. 게스트·보기 전용은 복사만.
- 관리자: §20 그대로. 서명 요청에 명령을 넣지 않으므로 PC는 열기 전에 명령을 모름. 지문 창 설명에 명령을 보이고, 명령은 폰 메모리에만 두었다가 새 관리자 세션의 빈 프롬프트가 보이면 봉인한 입력 한 번으로 보냄(20초 안에 안 보이면 보내지 않고 안내). 시작 폴더는 사용자 폴더. 이미 열린 관리자 세션으로는 보내지 않음.

### 21.3 복사와 붙여넣기
- 길게 눌러 복사(`SelectionText`, AI 세션의 두 줄 이상): 원문과 맞으면 원문, 아니면 폭 때문에 나뉜 줄만 합치고 들여쓰기를 뺌. 목록·표·로그·코드 줄과 확실하지 않은 줄은 줄바꿈 유지.
- 일반 셸(cmd, PowerShell, 관리자)에 여러 줄을 넣으면 먼저 물음(`CommandSheet.askLines`): 한 줄로 합쳐 넣기, 그대로 넣기, 취소. 마지막 줄 뒤에 Enter를 붙이지 않음. 길게 눌러 붙여넣기, 키보드 클립보드, 문구, 음성, 공유가 모두 `pasteText`를 지남. AI CLI와 전체 화면 프로그램은 전과 같음.
