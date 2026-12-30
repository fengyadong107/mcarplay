# Connection Diagnostics

[English README](../README.md) | [中文说明](../README.zh-CN.md)

Standard builds and all release builds export redacted reports. The explicitly
disclosed `remote/debug` diagnostic export described below is unredacted.

## For users (standard/release)

1. Reproduce the problem, then tap **导出脱敏诊断报告** on the main connection card.
   No computer, root or Shizuku is required.
2. If the app disappeared, reopen and export immediately. Do not reinstall or
   clear app data first: recent previous-process evidence is included automatically.
3. Review the text, then choose **分享文件**. Files are in `Download/mcarplay/`.
   Nothing is automatically uploaded.
4. Include the report ID, local failure time, reproduction steps, receiver model
   and firmware, screen message, and whether video, audio and touch work.
   Do not include passwords, pairing material or location screenshots.

For CarWith entry-stage failures, allowing **Notification access** for mcarplay
lets the report show whether a CarWith notification was observed while the seven
ports were closed. This reuses the existing media/music permission; it records
only the fixed CarWith package presence, foreground-service flag and timing, not
notification titles or text. Without that access the claim stays explicitly
unknown instead of treating "no notification seen" as "CarWith never started".

The log switch controls display, not file diagnostics. Clearing the UI console
does not erase report history. Long-pressing the log export icon includes larger,
still-redacted recent runtime history.

## Contents and retention

- App version/code/flavor, APK SHA-256 and signing-certificate fingerprint identify
  a build even when multiple APKs display the same version.
- Phone/Android/ROM and CarWith/CarLife versions, entry availability, permissions,
  Bluetooth/WLAN and active/bound network transports. Environment fields describe
  export time, not necessarily the state when the problem occurred.
- `bluetooth.identitySource` records where the phone's Bluetooth address came from
  (`SHIZUKU`, `SETTINGS`, `MANUAL`, `REMEMBERED` or `NONE`). Redacted reports exclude
  the address; remote/debug also includes the stored identity in its raw snapshot.
- Random process/attempt IDs correlate stage transitions, warnings, terminal
  reasons, elapsed time, media counts and coarse memory/thread samples. Critical
  events use JSONL schema 1, independently of verbose protocol logs.
- `MILESTONE` events (with a `milestone` field) record the first time an attempt
  reaches each phone-side step: `BT_LINK`, `IAP2_IDENTIFIED`, `IAP2_AUTHENTICATED`,
  `WIFI_CREDENTIALS`, `WIFI_JOINED`, `CTRL_INVITED`, `RECEIVER_RESOLVED`,
  `AIRPLAY_CONNECTED`, `PAIR_SETUP`, `PAIR_VERIFY`, `AUTH_SETUP`, `SESSION_SETUP`,
  `RECORD`; `FIRST_CARWITH_VIDEO`, `FIRST_VIDEO` and `FIRST_AUDIO_PACKET` carry
  `CARWITH_FRAME`, `FIRST_VIDEO` and `FIRST_AUDIO`. Repeats are not journaled and
  details hold only fixed tokens (`source=0x5703`, `port=fallback`, `savedTrust=true`).
  `PAIR_SETUP` is absent when saved trust was reused. The layers are independent:
  `IAP2_AUTHENTICATED` records the phone sending `0xAA05`; it does not prove local
  certificate/signature verification or imply `PAIR_VERIFY`. `AUTH_SETUP` records
  HTTP 200 and the response shape; the current implementation does not verify MFi
  certificates/signatures and still proceeds to SETUP after auth-setup errors.
  Bluetooth milestones belong to the attempt that was current when
  they arrived, so an attempt that a receiver restart began at Wi-Fi may lack them.
- After `EXPORT_SNAPSHOT` the report adds `STAGE_DURATIONS` (accumulated milliseconds
  per stage, `*` on the current one), `MILESTONES` (offset from the attempt start, or
  `none`) and, while waiting or after a failure, `BLOCKED_AT <STAGE>:<STEP>` naming the
  missing step (for example `PAIRING:HOMEKIT_PAIRING` after TCP connected but before
  pair-verify). The main card shows the same layers as a stepper; after 30 s from
  `BT_LINK` without `RECORD` it shows the observed Chery Arrizo 8 connection-window
  hint. The head unit measured 30.002 s from its own `TimerThread begin`, then
  stopped the failed attempt and deregistered Bonjour; a later success used a new
  upper-layer Start. Phone `BT_LINK` is only an approximate alignment point, and
  this hint neither stops the phone attempt nor promises an automatic retry.
  That window was observed only on that head unit. The report mapping and software /
  on-device checks are in [the Arrizo 8 regression matrix](ARRIZO8-PROTOCOL-REGRESSION.md).
- Source H.264 frames, video transport writes, native PCM chunks and sent audio
  packets are separate evidence. Writes do not prove receiver display or sound.
- When available, `MEDIA_SAMPLE` includes process totals for `gcCount`, `gcTimeMs`,
  `blockingGcCount` and `blockingGcTimeMs`. Compare consecutive records with the
  same process ID. These background samples cannot attribute an individual stall to GC.
- File logging uses one bounded writer. `debugLogDropped`, `debugLogWriteFailures`
  and `debugLogReadFailures` count rejected lines and storage failures since process
  start. An export waits up to two seconds for a queued file read before falling
  back to available UI logs. A forced process exit can lose pending lines.
- `SCREEN_OUTPUT` events and the snapshot field `screenSuspended` distinguish an
  intentional main-screen pause from transport stalling. While the head unit owns
  the screen, the report states that video is suspended instead of warning that no
  new frame was written. The state clears only after the first fresh IDR is sent;
  the screen stream socket, audio and keepAlive remain active.
- `RECEIVER_DETECTION` and `DETECT` notes contain the local wizard's fixed state,
  trial/stage, storage status and media/input counters. Private receiver bindings,
  installation secrets and environment/capability digests are excluded. Counts do
  not replace the user's picture, sound or input confirmation. See
  [receiver detection](RECEIVER-AUTODETECT.md).
- `BLUETOOTH_DIAGNOSTICS` is an in-process, per-attempt Bluetooth snapshot. `BT-DIAG`
  runtime lines record local iAP2/CarPlay SDP registration and listener state,
  observed bond/ACL changes, SDP query completion/timeout/not-started/error,
  RFCOMM socket creation versus connection failures and elapsed time, cancellations,
  incoming iAP2 target decisions, and capability-port connections. Peer numbers
  are local to a run; no names or addresses are included. Repeated identical
  outbound failures for the same peer are logged at most once per 15 s; every attempt is counted.
  The fixed summary omits exception text: only allowlisted exception classes,
  fixed reasons, `readRet`, numeric socket status, and known errno tokens survive. `READ_FAILED` does not
  distinguish a closed socket from a timeout when Android reports both possibilities.
  For a confirmed Chery target, `phase=CONNECT outcome=FAILED reason=CONNECT_DEADLINE`
  means the app requested closure of the outbound RFCOMM socket after eight seconds
  in `connect()`. The logged duration also includes socket creation and the time
  Android took to unblock. Incoming connections and the iAP2 handshake have separate
  lifetimes. The local timeout does not count as a fast handshake closure.
  Local registration is **not** evidence that the head unit saw the SDP records;
  capability-port connections are not iAP2 handshakes, and a zero count does not
  prove that the head unit never queried SDP. Snapshots end with the process;
  recent `BT-DIAG` lines remain in the existing bounded runtime history.
  Only remote/debug additionally records original exception stacks and exact
  peer addresses in `REMOTE-RAW` lines.
- `CARLIFE_SELF_TEST_DIAGNOSTICS` retains the current or last standalone source
  self-test snapshot in this process: entry request result and route (`ATTACHED`,
  `CARWITH_ENTRY`, `LEGACY_ROOT_SERVICE`, `CARWITH_SETTINGS`, or `NONE`), whether it began in
  the background, protocol state, elapsed time, parsed video counts, and the
  existing seven-channel connection attempt's progress. `pendingPort` is the
  current connect, `lastFailedPort` the last observed failure, and
  `openedThisAttempt` the ports opened in that attempt, possibly already rolled
  back. `allConnectedOnce` is historical, not a claim that sockets remain open.
  `CARLIFE-DIAG` lines carry a source-run ID and record entry, source environment,
  all-listeners-connected, stop and failure snapshots. No extra TCP probes are
  made: a second connection can reset CarLife's session.
- `CARLIFE_SESSION_DIAGNOSTICS` captures the live projection session at export.
  Its `touch` counters also appear in stop and failure snapshots. `reports` counts
  HID touch callbacks, `contacts` counts their input points, and `mapped` counts
  points mapped into the video. `downOk`, `moveOk` and `upOk` count successful
  local writes, including releases generated during cleanup. `notReady`,
  `noSocket` and `failed` distinguish rejected and failed writes. `maxWriteMs`
  measures the slowest write attempt. These counters contain no coordinates.
  A successful write does not confirm that the application acted on the touch.
- `HANDOFF` links an early Bluetooth disconnect to the Wi-Fi binding, receiver
  discovery and verification steps. `link` is a process-local number.
  `verified` means the saved pairing was verified. Check SETUP and the first
  video write separately before concluding that projection started.
  The `nsd` summary freezes when this discovery attempt stops. Distinguish
  `start_pending`, `start_failed` and `start_exception` from `no_service`,
  which requires a successful scan start. Check `found`, `attempts`, `failed`
  and `pending` for resolution delays or retries. `resolved`, `accepted` and
  `rejected` distinguish address resolution from receiver validation.
  `accept_pending` means validation was still in progress at the cutoff.
  Timing fields are milliseconds from the discovery request, with -1 for
  events that did not occur. The summary omits names, addresses and TXT data.
  A recognized Chery 450.14 stops after three seconds of empty discovery by default.
  Other eligible Chery handoffs retain `round=2`, a fresh scan of up to 1.5 seconds after
  a full three-second `round=1` with `nsd=no_service`. Both scans share the
  original Wi-Fi binding and 12-second handoff deadline. An incoming session
  takes priority. Discovery errors and rejected candidates do not trigger a second scan.
  Three experiments in `CheryExperiments` default to off. The control announcement
  and early notification experiments each restore the second scan when enabled.
  During this scan, `ctrl=requested` records one registration request for the
  phone's control service. It does not confirm service visibility or a receiver invitation.
  After two empty scans on the same bound network, `availability=early_transport`
  identifies a single retry on a previously recognized Chery 450.14. This moves
  the transport identifier before the Wi-Fi request and sends availability before
  waiting for credentials. An address-only reply still needs Wi-Fi credentials.
- The optional `LINK handshake role=responder` experiment marks a phone-initiated RFCOMM connection
  waiting up to 1.5 seconds for the paired receiver to start iAP2 after a fast close.
  A silent timeout pauses dialing for 30 seconds and does not count as a peer close.
  For manual starts, the first pause can keep the listener open after ACL loss
  until the original pause expires. It does not extend the outbound probe window.
  Compare `LINK 0x4300 written`, `LINK 0x4300 ACK` and `iap2 first_4301` within
  the same link. Their `atMs` values measure time since channel creation. They
  record completion of the last fragment's write, receipt of a cumulative ACK,
  and the read completing the first endpoint message. A link ACK alone cannot
  establish that the receiver started CarPlay. Missing evidence is marked `unconfirmed`.
- `CARWITH-ENTRY retry_refused` records one extra request to the public entry
  after at least five seconds of uninterrupted local command port refusals.
  It requires the same live session and the unlocked mcarplay UI in front.
  The original 25-second budget applies to foreground starts and self-tests.
  A partial connection or any other socket error disables this retry. The
  foreground retry, background recovery and handshake retry share one retry
  budget for the public entry. Check `entryRetries` for entry retries and
  `HANDSHAKE_RETRY` for the separate handshake event.
  `carwith.featureSwitch` describes only the global `ex_func_carWith` key
  (`UNSET` when absent). `carwith.connectionPrompt=UNKNOWN` means the app
  cannot read the separate CarWith setting labelled “连接与提示”.
- `CARWITH-ENTRY waiting_foreground` indicates that the public CarWith entry
  was requested in the background and the first local port (7240) kept
  refusing connections. Unlock the phone and open mcarplay from the existing
  connection notification. After 25 seconds, `await_unlock` allows up to
  20 more seconds on the same active session without polling the ports.
  Returning to the foreground tries the existing listeners first. If needed,
  `retry_foreground` records one new request with up to five seconds of
  startup time near the deadline. Check `LISTENERS_CONNECTED` and
  `FIRST_CARWITH_VIDEO` to confirm that CarWith actually started. The screen
  channel or network may close before the user returns. Self-test sessions
  keep the original timeout.
- After two consecutive outbound iAP2 failures within one second of each connection,
  a recognized Chery 450.14 pauses regular dialing and listens for the receiver.
  A pre-ready broken pipe counts toward this pause only. ACL changes and the end
  of the 30-second listener grace period do not restart regular dialing.
  **Retry CarPlay only** requests a single outbound probe and leaves audio profiles alone.
  `BLOCKED_AT BLUETOOTH:CARPLAY_ACTIVATION` indicates hotspot details arrived
  and the phone is waiting for the CarPlay endpoint.
- `BT-RECOVERY` tracks Bluetooth media (A2DP) recovery. The recognized 450.14
  requires explicit confirmation to interrupt Bluetooth audio. The older automatic
  path for a manually confirmed trial target still requires two pre-ready read
  closures within one second each and failure evidence on the same bound hotspot.
  An incoming connection breaks the streak. Observation mode
  keeps its 6, 6, then 30 second delays starting with the third fast close.
  Each client worker gets at most one automatic attempt. A confirmed manual retry can
  also run during backoff after repeated fast closures without a hotspot.
  Calls and other Bluetooth audio devices block both paths. Active media
  playback blocks the automatic attempt. When the system accepts the media
  disconnect, the app keeps listening for the car and pauses outbound dialing
  for eight seconds after the operation. Skipped attempts keep the usual backoff.
  `REQUESTED` means the system accepted a reconnect request. A subsequent
  `acl=REBUILT` records a disconnect and reconnect of the selected device
  within the observation window. `NO_REBUILD_OBSERVED` means no complete
  cycle was observed. `UNKNOWN` means a later cycle may have obscured the
  result. A superseded attempt may have no follow-up line. Confirm a new
  handshake and a real endpoint separately. If the system refuses the request,
  select the phone on the head unit and start CarPlay.
- On a detected Chery 450.14 in Auto or Chery mode, repeated `requestUI`
  events can share a screen rebuild until the first IDR write or three
  seconds after publishing the replacement stream. A new transfer to the car
  ends that wait. The follow-up logs `screenOutput` and `lastMedia`.
  `AUDIO: mediaSignal` records MEDIA transitions with `mainAudio` ownership.
  Check physical display and speaker output separately.
- `CARWITH_NOTIFICATION_PROBE` is a process-wide, read-only presence probe that
  reuses the existing notification-access grant. It records only whether a
  notification from `com.miui.carlink` was observed, whether
  `FLAG_FOREGROUND_SERVICE` was set, active counts, removals and elapsed
  timestamps. Notification keys, titles, text, progress and other content never
  enter the report or runtime log. `access=CONNECTED` means the listener is
  actually bound; `UNKNOWN` or `DISCONNECTED` cannot support a claim about
  whether CarWith started. In a CarLife attempt, `baseline=run` and
  `deltaPosts`/`deltaForegroundPosts` compare against the session start.
  `notification.accessEnabled` is the export-time settings-list value, not proof
  that the listener was bound or that a notification was delivered.
  `CARLIFE_SELF_TEST_DIAGNOSTICS` also carries the same probe snapshot with
  `commandFrames`; zero command frames after all seven ports connected is
  evidence of a silent protocol channel, not of a working cast session.
- Source environment fields describe the fixed CarWith/CarLife packages' enabled
  and system-app flags, declared/granted permissions, the CarLife connect-service
  declaration and caller permission, and the readable CarWith global feature
  switch. Export environment fields are still export-time observations; runtime
  `CARLIFE-DIAG event=ENV` records a source-start sample. Missing privileges are
  observations, not a diagnosis. Private consent preferences and actual other-app
  activity/process execution cannot be verified by these fields. `entry=REQUESTED`
  means the local `startActivity()` returned, not that CarWith received it.
- Read-only communication snapshot fields (`comm.*`) record the fixed `AudioManager`
  mode token, communication-device category (`TYPE_*`, no address or name), whether a
  target receiver is selected, whether the communication device address matches that
  target (`true`/`false`/`unknown`), `BLUETOOTH_CONNECT` grant state, the adapter-level
  HFP profile state token, and whether the communication route is Bluetooth SCO. Missing
  privileges or unavailable services stay `unknown`; no name, address, number, call or
  audio content is recorded. They are observations at the sample time, not proof of a
  call route or voice source.
- Voice-uplink observation lines for the CarLife microphone design (`CARLIFE-VOICE:`)
  are read-only and independent of any experiment switch. Voice-related command kinds
  (`0x10022/0x10023/0x10024/0x10026/0x10071/0x18072`) bypass the unknown-command sampling
  and are logged every time with kind, payload length, protobuf field shape, per-kind
  count and relative milliseconds; `0x10026` also prints repeated module subitems as
  `moduleId(moduleName)=status×count`. `0x58001` and zero-length `0x50006` on 9242 are
  counted (rate-limited log lines for repeated frames). A per-session summary
  (`本轮汇总 run=…`) is logged at session end and embedded in `CARLIFE_SESSION_*`
  summaries with counts for those kinds, `wakeupWithoutRecognition`,
  `prepareBeforeRecognition`, and the last `0x10024` to `0x10071`, `0x10022` and media
  re-initialization intervals. The separate `tx0x18072`, `tx0x58001` and `tx0x58009`
  counters count successful local writes across the session. A C100 round should
  increase only `tx0x58001`. The summary includes zero counts and omits audio samples,
  transcripts and CarWith's private microphone-source setting.
  `EVENT: changeModes params=…` and `EVENT: requestUI params=…` print plist structure
  (numbers preserved, strings/data reduced to lengths) so `appStates`, `entity`,
  `speechMode` and resource constraints can be reviewed without payload content.
  Control/event channel EOF callbacks are recorded as `EVENT: … EOF（连接代次 N）——停止麦克风实验`;
  in standardDebug they revoke an active microphone experiment and clear its authorization.
  For `requestSiri`, the event channel logs only the action, local sequence,
  relative milliseconds and whether action 2 was observed. The first command skips
  the generic parameter dump. Action 1 is optional prewarm. The first action 2
  signals a press. Action 3 releases the button without stopping capture.
  Only an idle, authorized `standardDebug` C100 session can forward the press as
  `0x68008` with key `0x21` on the existing CarLife TOUCH channel.
  `MIC_KEY` uses the event channel's `sequence`, independent of capture `round`.
  `ignored`, `cancelled` and `not-sent` indicate suppressed or unsuccessful attempts.
  `sent` confirms a local write. `request` means that when handling a real `0x10024`,
  the key had passed its pre-write checks and was still within the two-second
  window from the press. A screen tap can also cause
  that request. `timeout` ends the wait without retries. A key alone never opens
  a microphone, and later requests still follow normal C100 admission.
- The `standardDebug` home screen and car settings share one C100 permission.
  `MIC_CONSENT action=manual remember=true` records an explicit choice to remember
  one receiver. A future connection must match both the Bluetooth binding and
  the verified AirPlay receiver. The app stores a local digest and omits it from
  reports. `action=auto enabled=…` records the single standby attempt after the
  first successful video output and initial audio negotiation. `action=forget`
  clears future standby. Turning the mic off also forgets the current saved car.
  `MIC_REQUEST entry=0x10024 accepted=false reason=no-permission` marks a request
  without permission. Hints are limited to one per voice session and at least
  five seconds apart. A hint never starts capture. Granting permission after a
  request leaves duplicates blocked until voice exit or recognition end. Without
  a voice module start signal, the duplicate window is two seconds.
  `MIC_SESSION` logs enablement and revocation. Each rejected enable attempt logs
  `action=enable-rejected` once with a fixed reason such as `feedback-pending`,
  `binding-invalid`, `network-mismatch` or `call-busy`. Check `enabled` for the
  current permission state. It stays true if an existing permission survives a
  duplicate attempt. Authorization survives leaving the
  panel, expires on disconnect, and requires a fresh `0x10024` for each capture.
  Requests during capture or release are discarded. A call during standby or capture,
  a failed round or a lost binding revokes authorization. A pending release warning
  survives manual deactivation and blocks input on the same connection. Check the
  receiver and disconnect if the warning appears. `MIC_RESULT session=true` describes
  transport only. Normal use has no questionnaire or per-round automatic export.
- The optional parked check records each selection immediately as `MIC_CHECK`
  with `step`, `item` and `result`. Step 1 checks the permission alert in the
  dialog. Steps 2–4 cover screen taps, 5–7 steering wheel presses and 8–9 turning
  the mic off and back on. Step 10 checks automatic standby on a new projection
  with the same verified car. A manual activation cannot pass this check.
  `interrupted` records loss of permission after standby. `no_standby` means
  the user did not observe automatic standby while the car was still remembered.
  Use `item` across versions because the previous check had eight steps.
  `event=finished` and `event=ended` (early exit) include the selected answers
  again so they survive truncation of older log lines after reconnection.
  `completed` is the sum of `answered` and `skipped`, excluding any open question.
  Both paths export a local support report. The summary contains no car identity.
  These answers do not establish audio origin or physical button source.
- The old single-use panel has been removed. Historical reports may contain
  `C_100` (live uplink), `A1` (fixed phrase) and `B0_100` (capture only).
  Continuous use retains the C100 transport. Type 107 is disabled. Correlate
  `CAR-MIC:` lines by local `round` within the same process. On input lines,
  `mode=100` denotes the stream type and `experiment` identifies the test.
  - `MIC_REQUEST` records arming, entry, acceptance or rejection, and the debug phrase
    ID when applicable. C100/A1 authorization expires after 30 seconds without
    `0x10024`. The next panel refresh logs `MIC_RESULT` with `valid=false` and
    `reason=not-triggered`, then asks about `interruption`. Leaving the panel clears
    unused authorization. Older reports may include `MIC_NO_INPUT` with the no-input
    control's stop reason and duration.
  - `MIC_SETUP` records type, format, transport status, duration, echo flags and response
    shape (`response=streams=[type[:status],…] rootStatus=…`, `streams=missing`,
    `streams=invalid`, `root=empty` or `root=invalid`). It omits stream IDs, ports,
    addresses and payloads.
  - `MIC_RX` summarizes packet validation, loss, decode errors, samples, peak/RMS,
    `firstPacketMs` and `firstPcmMs`. C100 starts timing at `0x10024`
    (`timingOrigin=request`, including SETUP). B0 starts at the receive loop
    (`timingOrigin=receive`). `MIC_LEVEL` reports `samples`, `peakPct` and `rmsPct`
    over roughly one second of incoming type 100 audio. Percentages are truncated,
    so zero alone does not establish silence.
  - `MIC_VR_WRITE` records successful frames, bytes, queue drops, tail status and
    writer errors. For C100, compare `firstPcmMs` with `firstWriteMs` from the same
    request to the first successful 9242 write. A value of `-1` means the event was
    not observed. Local writes alone cannot confirm recognition.
  - `MIC_REPLY_AUDIO` splits C100 and A1 into `request` and `after-stop`. The latter
    includes release and up to five more seconds, ending early at feedback completion,
    reset or the start of the next C100/A1 round. An ignored `0x10024` from the
    current connection keeps the window open and sets `possibleOverlap=true`.
    `ignoredRequests` counts commands, which may include duplicates from one tap.
    `firstIgnoredRequestMs` measures time from stop to the first such command
    (-1 if none). Overlap makes attribution of later audio uncertain.
    MEDIA, TTS and VOICE counters cover format
    initialization, stops, PCM blocks, nonzero blocks, first arrival times, audio
    ownership and sender state. `nonzeroPhoneRunning` counts nonzero blocks with
    phone ownership and a running sender. UDP counts cover the whole output stream.
    Music and silence padding can contribute. Only the listener can confirm a reply.
  - `MIC_END` records the stop reason and remote release. When release is expected,
    check `remoteRelease=ok`, `observeComplete=true`, `observeMs>=3000` and
    `observePeerPackets=0`. `observeDrained` counts backlog removed before the window.
  - `MIC_RESULT` records `valid`, `reason` and `releaseWarning`. A valid round qualifies
    for mode-specific feedback. Each tap logs `MIC_OBSERVATION` with `round`,
    `mode`, `item`, a fixed `result` code and `complete`. C100/A1 ask about
    `recognition` (`matched`, `clipped`, `unexpected_result`, `no_result`, `audio_only`)
    and `reply` (`once`, `none`, `echo`, `distorted`). B0 asks about `capture`
    (`quiet_then_speech`, `speech`, `quiet`, `noise`). Incomplete rounds ask about
    `interruption` (`voice_ended`, `still_listening`, `no_ui`). The last answer,
    `exited` or `skipped` completes feedback and triggers a local support export.
    Unanswered items resume in the same process without restoring authorization
    or recording. Reports stay local. These events omit raw audio, packets,
    transcripts, keys and device identifiers.
- `POWER` notes record screen-off, screen-on, unlock and Doze transitions while
  streaming: interactive, keyguard locked/secure, Doze and battery-optimization
  exemption flags only. `STREAM_END_SCREEN_OFF afterScreenOffMs=…` marks a stream
  that ended while the screen was off. They locate lock-screen exits; they do not
  change any system state.
- Streaming runtime-log lines (numbers and codec parameters only):
  - `VIDEO: CarWith 参数集` and the phone encoder's `参数集` lines: SPS/PPS traits (profile, constraint flags, level, POC
    type, reference frames, VUI timing and reorder depth, CABAC, 8×8 transform) plus the avcC and config-header bytes;
  - `VIDEO: 透传码流统计` and `VIDEO: 转码统计`, written after 300 frames, then every 30 s, on a switch to transcoding
    and at stream end: slice/NAL composition, frame sizes, IDR intervals, send gaps, slow socket writes, queue drops,
    the time from the last sent IDR to each receiver `forceKeyFrame`, and how fast CarWith answers a key-frame request;
  - `VIDEO: 视频输出停滞` / `视频输出恢复` / `自动补救已用尽` from the output-health watchdog (issue #72 task C). The
    one-line diagnosis names the class it can prove: `写阻塞` (a `write`/`flush` has not returned, or the source already
    produced another frame), `编码器无输出` (input is flowing but the encoder produced no new frame), or `无输入`
    (CarWith itself has no new frame; **not** an encoder fault). Only `编码器无输出` triggers bounded key-frame
    requests (at most 3 rounds, ~5 s apart). A blocked write never does: a new IDR would queue behind the stuck write.
    At ~20 s the watchdog stops auto-remediation, logs `自动补救已用尽`, keeps the transport open and leaves the peer
    death decision to `TcpLiveness`. Main-screen pauses, orderly shutdown and session stop reset the watchdog without
    warning. These lines contain counts and classifications only.
  - `VIDEO: 透传队列已满` records overflow of the 16-frame queue. A fresh IDR replaces the remaining backlog after
    a dropped frame. While the phone owns the screen and the source keeps producing frames, the sender can retry
    an unanswered IDR request once, at least one second after the previous request completed. `waitMs` measures
    overflow to IDR admission. The stage maxima `queueMaxMs`, `lockMaxMs`, `sealMaxMs`, and `socketMaxMs` measure
    queue residence, lock wait, packet preparation including encryption, and transport writes including flush.
    Peaks can come from different frames.
  - `AUDIO: 外部 PCM 推流中` includes a 30-second window of real and silence input slots, maximum delay after a
    scheduled wake-up, AAC and UDP peak durations in microseconds, the gap between mixed PCM submissions,
    queued audio duration and oldest consumed chunk age in milliseconds. For MEDIA blocks that reach the sender,
    `sourceGapMaxMs` measures gaps at the bridge input, excluding STOP, and `bridgeMaxMs` includes waiting for
    the bridge worker, resampling and mixing. `staleDropMs` counts trimmed music,
    `overflowChunks` counts queue overflows and `aacInputDropTotal` is cumulative for the encoder. Check MEDIA
    STOP and INIT around a gap before treating silence slots as lost music.
  - `AUTO-PLAY` checks parsed MEDIA PCM for the current CarWith session, even if it arrived before the bridge started.
    TTS and voice prompts do not confirm music playback. The native PCM path skips the local AAC self-decode probe.
  - `AUDIO: 同步包反复 ECONNREFUSED` marks slower control-port probes on the matching [CHERY profile](RECEIVER-COMPATIBILITY.md).
    Check audio data packet counts and actual playback separately.
  - `VIDEO: 车机经屏幕数据口回传` / `车机关闭了屏幕数据口` when the receiver writes to or closes the video data port;
  - `TIMING:` drift of the receiver's clock against the phone's monotonic clock, and the timesync request interval;
  - `EVENT: 首次收到车机命令` (the structure of each new command type, never its values), `EVENT: 本轮车机命令统计`,
    non-200 event replies, the `modesChanged` reply shape and the full `/info modes`;
  - `SESSION: 本轮车机交互统计` (forceKeyFrame / requestUI / touch counts) and `CARLIFE: 入流门控` rejoin lines;
  - `AUTO:` manual-disconnect cooldown skips, including already queued service and controller starts. The 30 s cooldown is
    scoped to the selected receiver; a manual connection overrides it. A new connection waits for the previous teardown;
  - `PAIRING: stage=SETUP/VERIFY reuse=…` distinguishes registration from verification with a saved receiver identity.
    Only an explicit TLV authentication rejection invalidates saved trust; EOF, HTTP 403 and busy errors do not. Private
    receiver identity records remain in app preferences and are not added to the support report;
  - `AIRPLAY: TEARDOWN` records separate screen-stream and full-session responses before Bluetooth/Wi-Fi cleanup.
    `SCREEN:` logs a screen-only SETUP/RECORD after a mid-session screen relinquishment and a later `requestUI`.
    A 200 reply or fresh video writes do not prove that the receiver returned to CarPlay; check touch counts and user feedback;
  - `ENV:` at the first frame and every 60 s: Wi-Fi RSSI, frequency, standard and link speeds, estimated
    bandwidth, thermal status, interactive, power-save and battery level. SSID and BSSID are not recorded.
- Uncaught stacks and up to five exit records from this app only; an available
  recent crash/ANR trace is capped at 64KB. Other apps' logcat is not read.
- Default redacted runtime tail: 512KB; remote/debug export tail: up to 4MB.
  Journal: two 128KB segments; runtime storage: two
  approximately 2MB segments. Truncation is marked. History is bounded, not
  permanent; clearing app data removes it.

Redacted exports remove common credentials, key fields, wire dumps, contact/location fields
and URLs. Both support-report redaction and the read-only debug bridge log API mask
`connId` and `streamConnectionID` values in retained logs, including older entries.
MAC/IP addresses and known receiver/network names use report-local
aliases. Details redacted before journal storage use generic placeholders, not
cross-event identities. APK/signing fingerprints are deliberately retained.
Arbitrary free text cannot be guaranteed anonymous: review before sharing.

### Unredacted remote/debug export

`DiagnosticExportPolicy` permits raw exports only when flavor is exactly `remote`,
build type is exactly `debug`, and the debug flag is true. Even a debuggable
release build remains redacted. There is no preference or server command that enables
raw export in standard or release. The raw path skips report redaction for runtime
logs, timeline detail, summaries and this app's exit records. Newly recorded
remote/debug timeline details and exception stacks retain their original text;
text already discarded at the source by an older version cannot be recovered.

Raw reports have `privacyMode=UNREDACTED_REMOTE_DEBUG` and `-raw.txt` filenames.
They can contain names, MAC/IP addresses, hotspot details and passwords or pairing/
session data already present in retained logs or wire dumps. The debug setup
screen and update-resume prompt disclose the scope; an export notice precedes
writing the file. The exported file is shared manually. An enabled, configured
remote bridge continues to stream runtime logs under its existing behavior.
The external agent log API still applies its existing redactor and is not a
new raw-download or command endpoint. Its browser viewer (`/log-viewer/`) holds
no data: it needs the same read-only bearer token, keeps it only in the tab's
session storage, and its whole-file export (`/api/v1/export`, up to 64 MB) is
redacted server-side with one redactor so `<NAME-n>` aliases agree across lines.
Paged views redact each response separately, so aliases can differ between pages.
`tools/debug-bridge/local-viewer.mjs` serves the same page on this machine only
(`127.0.0.1`) and forwards the caller's token to the bridge; it stores no token.
Against a bridge without `/api/v1/export` it rebuilds the file from pages and
marks the download `X-Export-Mode: paged`, since aliases may then differ by page.

Additional `raw.*` export fields are supplied by the remote source set on the
background export thread: build fingerprint/ABI, stored phone/target Bluetooth
identity, paired-device cached classes/UUIDs, current WLAN identifiers and link
state, network handles/addresses/DNS/routes/interfaces, the fixed app/CarWith/
CarLife packages' version/UID/path/signing certificates/permissions/services,
component enabled settings, and this process's thread stacks. The collector
checks the same remote/debug guard before reading. It neither queries all
installed apps nor reads another app's private storage or system logcat.
Ordinary Android permission restrictions and privacy placeholders still apply.
No new permission request, active SDP/port probe, or shell command is added.

Collection remains bounded: up to 64 paired devices, 32 networks/interfaces,
96 services per selected package and 96 threads with up to 24 frames each.
Individual raw fields are capped at 64,000 characters and marked with
`raw.<field>.truncated=true` when capped. Original exception records are capped
at 24,000 characters; the existing rotating log and journal budgets still apply.

### Bluetooth capture analysis (`BTSNOOP`)

Apps cannot enable or read the Bluetooth HCI snoop log, so the main screen's
"Bluetooth capture analysis" page (`diagnostics/btsnoop/`) analyzes a bug report
instead. The user sets the HCI log to *Enabled* (on Android 13 the GD stack treats
*Filtered* as off), restarts Bluetooth, reproduces, takes a bug report and shares it
to mcarplay (`ACTION_SEND_MULTIPLE`, `application/vnd.android.bugreport`) or picks the
zip or a raw `btsnoop_hci.log`. The page streams `FS/data/misc/bluetooth/logs/btsnoop_hci.log*`
out of the zip (one nested zip level) without copying, storing or uploading it.

Each analyzed file appends `BTSNOOP:` lines to the debug log, so later exports include them:

- local class of device, local name length, every Write EIR (byte use, 16/128-bit UUID
  counts and completeness, CarPlay `2d8d2466` and iAP2 `…cafe` presence) and the
  discoverable windows with whether the EIR in effect carried CarPlay;
- per peer, numbered by first appearance: class of device, ACL connections by initiator,
  Simple Pairing results and L2CAP connections by PSM;
- each SDP query in both directions: PDU, search pattern, byte limit, responses,
  continuation requests, status (`完成`, `请求方中止续传`, error, unanswered, open at end),
  attribute bytes and records by service class, with index, byte offset and RFCOMM
  channel for CarPlay and iAP2 records;
- factual conclusions, such as whether the peer received a CarPlay record or stopped
  continuing before it.

Addresses, device names, service names, link keys and packet bytes never reach the output.
A capture shows only what was on the air during that run; it is not vehicle-compatibility evidence.

## Maintainer workflow

```bash
python3 tools/analyze_diagnostics.py /path/to/mcarplay-log-...-diagnostics.txt
```

The offline tool summarizes the last five retained attempts. The QQ bot in
[`tools/logbot/`](../tools/logbot/README.md) builds a user-facing diagnosis on top of it;
update its `rules.py` when adding a `DiagnosticCode`. Correlate `process`,
`attempt`, `stage`, `elapsedMs`, `code` and counters with logs and user observations.
`track` separates CarPlay attempts (`carplay`) from CarWith self-tests (`self_test`);
the two never supersede each other. Showing a permission dialog is not recorded;
only a denial is.

### Remote connection/source diagnostic APK

```bash
./gradlew -Pmcarplay.diagnosticsBuild=true :app:assembleRemoteDebug
```

This produces `app/build/outputs/apk/remote/debug/app-remote-debug.apk`, package
`com.mcarplay.app.rd`, version `0.1.3-rd-diag3-debug`. It can update the existing
remote debug app when signed with the same debug key. Bridge settings and phone
identity stay in that app's storage; it does not update the standard app.
Stop the standard app before a controlled test. Start the diagnostic app, select
the target, start the connection, then select the phone in the head unit's Bluetooth
list. After about a minute, export the report and note whether the head unit
labels the phone as supporting wireless CarPlay.

For a standalone source failure, stop CarPlay and other CarLife sessions, keep
the phone unlocked and mcarplay in front, then run **CarWith 出流自检** for about
30 s and export. This does not require a head unit. The snapshot distinguishes
which of the seven ports is still pending from handshake/first-frame failures.
The older `-Pmcarplay.btDiagnosticsBuild=true` flag remains an alias for this
diagnostic build; it no longer produces the earlier `btdiag1` version.

The existing bridge log stream and support export both include the diagnostics.
The bridge command whitelist also accepts read-only `get_bluetooth_diagnostics`
for the current snapshot, including a still-pending RFCOMM connect. The bridge
also accepts `get_carlife_diagnostics` to read the current/last source self-test
snapshot without starting or stopping it. The external agent log API remains
read-only and does not expose command execution. No new
permissions, arbitrary shell, automatic support-report upload, or connection
fallbacks are added. An APK build and JVM checks do not establish Android 13 or
vehicle compatibility; the affected user's phone/head unit must still be retested.

| Code | Next check |
| --- | --- |
| `BT_PERMISSION`, `BT_DISABLED` | Bluetooth permission denied, or Bluetooth switched off. |
| `WIFI_PERMISSION` | Android 13+ nearby-WLAN-devices permission denied. |
| `LOCATION_REQUIRED` | Android 12 WLAN permission/location-service prerequisite. |
| `ENDPOINT_PENDING` | Awaiting receiver information; not a terminal failure. |
| `BT_LINK_CLOSED` | Control link ended before session establishment. |
| `WIFI_JOIN_FAILED` | Check WLAN, nearby-device permission, system join confirmation and hotspot. |
| `WIFI_LOST` | The car Wi-Fi binding was lost or replaced. During ordinary discovery this ends the attempt before pairing. Check the next Wi-Fi join and any late `0x4301`. |
| `PAIRING_FAILED` | AirPlay pairing responses and receiver state. |
| `SETUP_FAILED` | SETUP status and advertised capabilities. |
| `CARWITH_FAILED` | Component versions, entry, original permissions, handshake and source video. |
| `CARWITH_HANDSHAKE_FAILED` | A command-channel decryption failure interrupted startup. An eligible foreground session may reopen the public entry once before video initialization. Check `HANDSHAKE_RETRY` and the first frame. |
| `CARWITH_COMMAND_PORT_REFUSED` | The public entry was requested. Every attempt through the timeout (at least two) failed at 7240 with a refusal, so `commandRefusals` equals `attempts`. Check “连接与提示” in CarWith settings. If enabled, wait a few seconds after stopping and repeat the self-test. |
| `CARWITH_ENTRY_BLOCKED` | The listener wait timed out after a background entry request. This alone cannot confirm a system block. Check “连接与提示” in CarWith settings and reconnect with mcarplay in front. |
| `CARWITH_ENTRY_NOT_OBSERVED` | The notification listener was bound, no CarWith notification was observed during the wait, and the seven ports stayed closed. This is not proof that CarWith's code never ran, but it points to entry/activation rather than the later protocol. Keep mcarplay in front and start Baidu CarLife wireless connection from CarWith settings. |
| `CARWITH_ENTRY_STATUS_UNKNOWN` | The seven-channel connection timed out without a notification listener. The report cannot determine whether CarWith started. Check “连接与提示” in CarWith settings and retry the self-test after a few seconds. Notification access is optional. |
| `CARWITH_LISTENERS_PENDING` | A CarWith notification was observed, but the seven ports stayed closed. CarWith reached at least its notification/service phase; check the CarWith and Xiaomi CarLife versions and restart the factory wireless connection. |
| `CARWITH_PROTOCOL_SILENT` | All seven ports connected but the command channel delivered no CarLife frames. Listening sockets are not a valid cast session. Stop the existing CarWith connection and restart Baidu CarLife wireless connection from CarWith settings. |
| `CARWITH_BUSY` | Stop the standalone self-test before starting a formal CarPlay connection. |
| `VIDEO_CLOSED` | Transport ended. Status `stopped` after frames were sent (normal end, e.g. receiver off); `failed` if none were sent. Reset/broken pipe alone does not establish receiver crash. |
| `AUDIO_UNAVAILABLE` | Audio setup failed; video may continue. Inspect format and input/output counts. |
| `UNCAUGHT_EXCEPTION` | Captured stack; worker exception does not necessarily mean process death. |
| `USER_STOP`, `SUPERSEDED` | Expected user stop or replacement, not a connection defect. |
| `CONNECTION_INCOMPLETE` | Ended before pairing with no more specific cause; an `EXCEPTION` note carries any stack. |
| `DETECTION_TIMEOUT` | Explicit receiver detection reached its eight-minute pre-video budget; unobserved capabilities remain unverified. |

A missing END may mean an active session, abrupt termination or truncated records.
No exit records does not prove no previous exit. Do not attribute an old low-memory
record to a later reset without matching timestamps and receiver-side evidence.
Local car Wi-Fi without Internet validation is not by itself a connection failure.
Bluetooth may close normally after the network iAP session takes over (WinPlay
1.2.4 does this). An ACL disconnect must not stop a running Wi-Fi video sender.
The auto-stop path before video starts records `BT_LINK_CLOSED`; an explicit user
stop records `USER_STOP`. Automatic teardown must not be labelled a manual stop.
`COMPAT:` entries show the selected receiver family, pairing and Bluetooth policy,
and fixed rule IDs. They contain no additional raw device identifiers. See
[receiver compatibility](RECEIVER-COMPATIBILITY.md) for matching conditions and
version boundaries; a matched policy does not establish device support.
Repeated `ENONET` with an active Wi-Fi and `network.bound=unknown` calls for checking
an expired process network binding before treating it as an AirPlay pairing defect.
An uncaught exception is associated with the active attempt at capture time; this
does not prove that attempt created the failing thread. Inspect the stack and timing.

## 中文快速反馈

复现后点击首页 **导出脱敏诊断报告**，检查后分享文件。若应用意外消失，重新打开后立即导出，
不要先重装或清数据。请提供故障时间、步骤、接收端型号/固件、屏幕提示，以及是否有画面、声音和触控。

报告包含最近进程关键事件、阶段错误码、输入/发送计数、内存采样、堆栈和系统退出记录；
无需电脑、root 或 Shizuku，不会自动上传。“显示日志”只影响界面；长按日志导出按钮可取更大历史。
维护者可用上述离线脚本生成摘要。

排查断音时，先对照 MEDIA 停止、初始化和手机解锁时间，再看音频 30 秒窗口内的输入间隔、队龄、过期音乐回收量、
唤醒延迟、AAC 和 UDP 耗时。视频队满后的 `waitMs` 记录新关键帧入队前的等待时间。排队、锁等待、加密封包和
网络写入的峰值可能来自不同帧。对比同一进程相邻 `MEDIA_SAMPLE` 的 GC 累计值可辅助排查。
若 `debugLogDropped`、`debugLogWriteFailures` 或 `debugLogReadFailures` 大于零，请同时核对日志完整性。

已确认的奇瑞目标主动拨号时，`connect()` 等待 8 秒后应用会请求关闭本次出站连接，记录 `reason=CONNECT_DEADLINE`。
`elapsedMs` 还包含创建 socket 和系统解除阻塞的时间。此超时不计入握手快断，车机回连和已建立的会话仍按原策略处理。
已识别的奇瑞 450.14 连续两次出站协商未就绪且在一秒内断开，手机暂停常规拨号并保留回连监听。写端断管仅计入暂停，
不授权断开媒体音频。手动启动首次退避的 ACL 掉线保护最多 30 秒，到期不会自动恢复拨号。「仅重试 CarPlay」只探测一次。
收到热点凭据仍在等待地址时，报告记 `BLOCKED_AT BLUETOOTH:CARPLAY_ACTIVATION`。确认热点已绑定且等待满 5 秒，或确认停拨后，
按首页提示点车机蓝牙列表中本手机旁的 CarPlay 图标。`BT-RECOVERY result=REQUESTED` 表示系统受理了媒体重连。随后同一目标在观察窗内断开并恢复才记
`acl=REBUILT`。`NO_REBUILD_OBSERVED` 表示未观察到完整过程，`UNKNOWN` 表示后续记录可能覆盖了结果。交接被接管时可能没有后续记录。
已识别的 450.14 在交接首轮正常运行满 3 秒且 `nsd=no_service` 时停止扫描。其他符合条件的交接保留最长 1.5 秒的第二轮扫描。
响应方握手、提前通知、补发控制服务公告默认关闭。后两项任一开启时恢复第二轮扫描，共用原 12 秒交接期限。
补扫期间 `ctrl=requested` 只表示请求重新注册手机的控制服务。仍需检查注册结果和车机邀请。
已识别的奇瑞 450.14 在同一热点两轮均未发现服务后，可在下一条满足声明条件的链路上试一次
`availability=early_transport`，先发传输标识和热点请求，随即发可用性通知。仅收到地址时仍继续等热点凭据。

`LINK handshake role=responder` 表示手机主动拨通后等待已配对的车机发起协商，最多试一次、等待 1.5 秒。
静默超时会退避 30 秒，不计作对端断链。手动启动后的首次退避可将回连监听保留至原退避到期，不延长主动探测窗口。
同一链路的 `LINK 0x4300 written`、`LINK 0x4300 ACK`、`iap2 first_4301` 分别记录末片写出完成、链路累计确认、
读到首条完整端点消息。三者的 `atMs` 都从通道创建起算。链路确认不能证明车机已开启投屏，`unconfirmed` 表示缺少确认。

普通连接在 `WIFI_JOINED` 后、首次交给 AirPlay 客户端前丢失或更换绑定时，以 `WIFI_LOST` 结束本轮发现。
等待邀请和 mDNS 的任务会退出，旧邀请和解析缓存清零。若蓝牙仍在且有尚未消费的真实 `0x4301`，可用该帧重新入网。
热点仍有效但未发现服务的 `nsd=no_service`、奇瑞提前断链恢复和已开始的配对或推流分别走原流程。

收到 AES 种子后先回 ACK。有效的空载荷 `ENCRYPT_READY` 才开启命令解密。加密就绪且渠道准入通过前，语音相关命令只记录脱敏观察。
首轮在种子后收到额外非空明文时开始限时等待 READY，通常为 5 秒。已附着且启用首帧观察的会话额外留出补入口时间，默认合计 13 秒。
后续状态帧不延长时限。等待超时按普通失败结束，不触发解密重试。种子后完全静默时不会启动这项计时。

正式投屏在视频初始化前明确遇到命令通道解密失败时，旧七路退出、会话仍有效且应用在前台才可重试一次公开入口。
`HANDSHAKE_RETRY` 记录入口请求结果。重试时七路连接和命令握手各有 5 秒等待预算。若仍报 `CARWITH_HANDSHAKE_FAILED`，
请在前台重连，必要时执行 CarWith 自检。RECORD 后首帧写出前失败的 END 行包含 `recordToEndMs` 与 `firstEndSource`，
分别表示距首次 RECORD 的毫秒数和最先报告结束的本机组件，不能据此认定车机主动关口。

自动或奇瑞预设识别到 450.14 时，切回主屏后新流写出首个 IDR 前的重复请求可合并。新流发布满 3 秒或车机再次接管即解除等待。
结合 `screenOutput`、`lastMedia` 与 `AUDIO: mediaSignal` 的 `mainAudio` 归属，分别核对视频写出、音乐暂停与音频归属。

`AUTO-PLAY` 依据本轮 CarWith 的 MEDIA PCM 判断音乐是否已起播，包含音频桥启动前的有效数据，导航提示不参与判断。
原生 PCM 路径跳过本机 AAC 首帧解码自检。`同步包反复 ECONNREFUSED` 表示符合条件的奇瑞车机进入控制口降频探测，
音频数据发送量和实际出声需另行核对。

推流时运行日志还会记录 CarWith 与手机编码器的 SPS/PPS 特征、透传/转码码流统计（含车机要关键帧距上个 IDR 的时间）、
车机时钟漂移、车机命令统计与结构、屏幕数据口回传或关闭，以及每分钟的 Wi-Fi 信号/速率、温控与电量（不含 SSID/BSSID）。

首页卡片按「蓝牙 › 入网 › 发现 › 配对 › 会话 › CarWith › 画面」显示每层状态与耗时、最近到达的里程碑和当前层还缺的那一步；
报告里对应 `STAGE_DURATIONS`、`MILESTONES` 和 `BLOCKED_AT` 三行，日志里是带 `milestone` 字段的 `MILESTONE` 事件。
各层相互独立：iAP2 认证通过不代表 AirPlay 配对成功。自蓝牙链路起 30 s 仍未激活会话时，卡片会提示艾瑞泽 8 车机此时会自行重置重连；
该窗口只在这台车机上观察到。

手机日志能确定已记录的阶段和事实，但不能保证还原所有车机内部故障，必要时仍需接收端日志。
“收到源数据”“已发送”“接收端显示/有声”是不同证据层级；分享前仍需检查自由文本中的隐私。


目标蓝牙 SDP 摘要中的“接收端 iAP2(…caff) 服务”仅表示该出站 RFCOMM UUID 是否存在，
不代表无线 CarPlay 的完整能力判定。未声明它的车机仍可能主动回连手机 `…cafe` 服务；
例如 2026-10-31 奇瑞实测。手机正常连接期间同时公告 CarPlay 能力 UUID，停止监听时一并撤销。

连接/源端排查包使用上面的构建命令，版本为 `0.1.3-rd-diag3-debug`，沿用 remote 调试桥。
新增 `BT-DIAG` 日志和 `BLUETOOTH_DIAGNOSTICS` 摘要，也可用桥命令 `get_bluetooth_diagnostics`
只读查看正在阻塞的连接、累计失败、配对/ACL 事件和回连接受/拒绝计数。固定摘要只保留原因、异常类型和必要数字；
仅 remote/debug 另外记录原始异常和实际地址。旧轮迟到回调不能覆盖新轮结果，没有新增权限或连接兜底。
本地公告成功不等于车机已识别；仍需用户在原车上复现，并反馈车机是否显示支持无线 CarPlay。
2026-11-06 起两项本机公告共用生命周期：任一监听结束或蓝牙关闭即撤销整组，`SERVER_STOPPED recordsReleased=true` 表示
本地注册与监听状态已清除；用户仍请求连接时可最多自动恢复三次，连续立即监听失败也受该上限约束。
重新注册仍只记录 `SDP_REGISTER outcome=OK evidence=LOCAL_REGISTRATION_ONLY`，不增加车机已识别或回连计数。
手动停止后不因蓝牙重开或旧恢复任务再次公告。实现与模拟器证据见 [HyperOS 手机兼容记录](HYPEROS-PHONE-COMPATIBILITY.md)。

独立自检失败时，先停正式连接并保持解锁，在前台运行「CarWith 出流自检」约 30 秒后导出。
`CARLIFE_SELF_TEST_DIAGNOSTICS` 和远程只读命令 `get_carlife_diagnostics` 会保留本轮/最近一次
入口请求结果与路径（已有会话附着、公开入口、root 旧版服务或原厂设置页）、后台状态、等待时长、最后失败端口、部分连入端口及协议/源帧计数。
诊断只观察原有七路连接，不额外探测端口。报告还列出 CarWith/CarLife 的启用、系统应用和权限状态，
以及 CarLife 服务声明；这些字段不能替代 CarWith 内部运行日志或证明某项未授权就是根因。

按用户要求，第三版仅在 `remote/debug` 取消导出脱敏，文件标记 `UNREDACTED_REMOTE_DEBUG` 并带 `-raw` 后缀。
手机调试页、重装续接和导出前均告知收集范围，导出默认带最近约 4MB 运行日志，并增加实际蓝牙/网络标识、
配对服务缓存、网络地址/路由、指定组件版本/权限/服务、签名指纹和本进程线程栈。已有日志中的凭据或线上报文也不再过滤。
standard 和所有 release 保持脱敏；服务器只读日志 API 仍按原规则脱敏。新版需重新复现，旧版已在源头删掉的内容无法恢复。

蓝牙抓包分析：普通应用不能开启或读取 HCI 日志，所以主界面「蓝牙抓包分析」改为分析系统错误报告。
开发者选项里把「蓝牙 HCI 信息收集日志」设为「已启用」（Android 13 的「已过滤」等于关闭），关开一次蓝牙后复现，
再「提交错误报告」并分享给 mcarplay，或在页面里选择 zip / `btsnoop_hci.log`。文件只在本机流式解析，不复制、不保存、不上传；
结果以 `BTSNOOP:` 写入诊断日志，只含时间、计数、CoD、服务 UUID 和结论（EIR 是否含 CarPlay、车机 SDP 是否收到 CarPlay 记录或中途停止续传），
不含地址、设备名、服务名和链路密钥。错误报告原件含大量个人信息，不要转发。


### CarWith system-log export (remote flavor only, 2026-11-04)

The remote-debug settings page offers **导出 CarWith 系统日志** and a separate share button.
Reproduce the failure first, then export promptly: this reads recent buffers rather than starting a continuous recording.
The fixed bridge command `export_carwith_system_logs` performs the same local export and returns only its status/path;
it does not upload the system-log body or append it to the bridge's runtime log. Share the file explicitly after review.
There is no arbitrary remote shell or ADB command execution field.

Choose either an already running, authorized Shizuku instance, or grant the remote package development permissions from a computer:

```sh
adb shell pm grant com.mcarplay.app.rd android.permission.READ_LOGS
adb shell pm grant com.mcarplay.app.rd android.permission.DUMP
```

Root is not required for the ADB grant route. Keep the remote app in the foreground and allow the system's device-log prompt
when shown (Android 13+). A ROM may reject grants or restrict logs; permission granted is not proof of complete visibility.
Without Shizuku or READ_LOGS, export stops with these instructions rather than presenting this app's own log as system evidence.
Without DUMP, the ADB route marks service sections unavailable. To revoke these development grants:

```sh
adb shell pm revoke com.mcarplay.app.rd android.permission.READ_LOGS
adb shell pm revoke com.mcarplay.app.rd android.permission.DUMP
```

The report contains up to 2,000 recent logcat records for fixed CarWith/CarLife, CTA/security-center, activity-manager,
crash and lifecycle tags; two package-scoped service dumps; TCP listener state; and read-only feature/app-op values.
System activity-manager tags can also mention other apps. Each command retains at most 256 KB per output pipe, with
concurrent draining and a deadline (5 seconds; 30 seconds for the ADB logcat consent prompt). Exit, timeout and truncation
are reported independently; a saved file or missing event does not establish successful/failed component execution.
Files are always passed through `DiagnosticRedactor`, including on raw remote-debug builds, and saved separately to
`Download/mcarplay/mcarplay-carwith-system-*.txt`. Review before sharing; arbitrary third-party log text may contain private data.
The permissions, UI, collector and bridge command are all in `src/remote`; standard builds do not include them.
