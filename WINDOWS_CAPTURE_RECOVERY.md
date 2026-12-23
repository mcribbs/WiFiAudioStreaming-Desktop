# Windows loopback recovery

## Failure and scope

The Windows backend is polled by the server coroutine. It has no autonomous
capture thread to restart. Before this change, GetNextPacketSize and GetBuffer
errors broke the polling loop, returning zero or a partial buffer. ReleaseBuffer
failures were ignored. Kotlin treated zero as idle and kept the stream active.
An invalid client could therefore produce a flat spectrum indefinitely. Stopping
streaming disposed the client and starting again enumerated the render device,
negotiated its mix format and started a new client.

The old code also returned early from several partial opens without cleanup,
and allowed initialization, reads and COM teardown on different pool threads.
The original incident lacks an HRESULT and a pre-sleep endpoint ID. Device
invalidation is a supported explanation, not a proven trace of that session.

## Behavior

* A single per-session Windows owner thread serializes WASAPI start, read and
  release. A process-wide guard protects the native singleton. Partial starts
  unwind COM, mute state, notification registration, audio interfaces and
  buffers. Normal polling waits at most about 100 ms for idle packets (20 ms
  with microphone mixing), excluding OS call latency.
* A [Windows power callback](https://learn.microsoft.com/en-us/windows/win32/api/powerbase/nf-powerbase-powerregistersuspendresumenotification)
  sets an atomic flag on automatic resume. The next read consumes it. The
  optional user-present event does not trigger a second restart. A wake
  deliberately replaces the pre-sleep client even if the old one reports no
  error. A failed notification registration is reported as an open failure.
* Read and buffer-release errors propagate to Kotlin. Every two seconds during
  polling the engine checks endpoint state and the console default ID. A
  changed default causes re-enumeration using the existing preference for
  physical outputs. This also covers a normal output returning after a fallback
  opened. The selected ID can legitimately differ from the default.
* Neither empty polls, silent flags nor zero-valued PCM trigger a restart.
  Retrying an interrupted stream waits 300, 500, 1000, 2000, then four times
  4000 ms (19.8 seconds of delay total). Five seconds of successful polling
  resets the budget. Cancellation interrupts backoff and stop prevents a
  delayed reopen. Initial startup still reports failure immediately. Exhaustion
  ends the session with a visible error. No attempt is made to forcibly kill
  a thread wedged inside a driver call.
* Recovery stays inside readFrame. The server retains its multicast socket,
  sequence, sample position, beacon job and security context. A receiver can
  still time out during sleep or lose its network membership. In particular,
  the v2 client can disconnect after six seconds when expecting beacons.
  Rejoin the existing server if needed. Network interface changes are outside
  this fix. No silence probe changes volume or mute settings.

## Source comparison

The fork at 2cbd455 is 15 commits past v1.2 (abdc0ab). Upstream 3163745 is
41 commits ahead of the fork with no fork-only commits. The macOS contribution
c1c40c5 was merged in #37 (94310bb) and followed by 40d2602.
Upstream 935f1b6 reports failed reads and addresses a separate endpoint mute
problem. 9e7ab79 and dbe31a1 include native stability work, 1cc018e handles
network recovery, and 3163745 adds output selection and bounded reopen after
read errors. None explicitly replaces a stale but error-free session on S3 wake.
This change adapts the MinGW property key and library spelling from 4a9eb28,
and uses the error/reopen approach independently. No upstream merge, registry
mute workaround, device picker or protocol upgrade is needed.

## Checks

Build with JDK 17 and the project's Windows CMake/MinGW toolchain. Rebuild the
DLL from source, as the Gradle copyNativeLib task does. The checked-in binary
is not the new build. The checks are executable Kotlin main classes, following
the existing test convention. Run each in a separate process with main and
test classes, resources and runtime dependencies on the classpath.

* WindowsCaptureCheck covers startup, idle reads, read exceptions, invalidation,
  failed reopen followed by success, ownership, repeated recovery, stop during
  backoff and exhaustion including a client that opens but fails immediately.
* WindowsMulticastCheck uses synthetic PCM, the v2 packetizer, two loopback
  receivers and TTL zero. It checks sequence, sample position and source port.
  This is a transport harness, not an end-to-end test of the server or LAN.
* WindowsLoopbackCheck polls real loopback without muting or saving samples.
  Add --render-silence to render zeros and require capture frames. For
  --simulate-resume compile src/test/native/windows_capture_test.c instead of
  audio_engine.c with the same JNI headers and link options. Put that DLL at
  native/windows/x86_64/audio_engine.dll on the test classpath ahead of main.
  It injects failures at each WASAPI packet operation, checks a valid silent
  packet and invokes the actual resume callback. Never ship this test DLL.

## Physical S3 validation

1. Save the existing server settings and fully quit the installed app, including
   its tray icon. Extract the test ZIP to a short writable local folder. Run
   Test-WFAS.cmd there and leave the console open. It starts the GUI once and
   appends stderr to capture-test.log. It uses the normal user profile. Do not
   enable any new startup or CLI installation options.
2. Check Native Audio Engine, multicast group and port, security and mute
   settings. Start streaming if needed. Connect a Mac and a Windows client.
   Play recognizable audio and verify the spectrum and both clients. Pause
   for at least a minute, resume playback and verify no reopen during quiet.
3. Save open work. Confirm S3 is available with powercfg /a. Use Start > Power
   > Sleep, wait at least 60 seconds, wake and unlock. Confirm Kernel-Power
   130/131 and Power-Troubleshooter 1 in Event Viewer > Windows Logs > System.
   Resume audio without touching WFAS. Look for Windows automatic resume or a
   failed operation, a reopen attempt, selected/default IDs, then first samples
   delivered. Kotlin timestamps are UTC. Samples alone do not prove audibility.
4. Verify the spectrum moves again and both clients hear playback or can rejoin
   without restarting the server. Compare the selected IDs and Windows output
   before and after. Check Microsoft-Windows-Audio/Operational event 65 for
   unplugged, missing and active transitions. Repeat three times, including
   sleep while idle and while playing. Check for duplicate servers, growing
   thread or handle counts, and unexpected volume or mute changes.
5. If practical, temporarily select another working output, then return to the
   original. Confirm the new selected/default IDs. Stop during a retry and
   confirm no later reopen. Start again and verify normal playback.
6. Quit the test GUI and relaunch the installed application to roll back.
   Preserve the log locally for diagnosis. It can contain endpoint IDs.
