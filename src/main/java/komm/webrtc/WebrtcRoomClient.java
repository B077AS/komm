package komm.webrtc;

import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutionException;
import org.kordamp.ikonli.materialdesign2.MaterialDesignS;
import komm.webrtc.e2ee.VoiceIdentity;
import komm.webrtc.e2ee.DeviceVoiceIdentity;
import com.google.gson.Gson;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.Device;
import dev.onvoid.webrtc.media.DeviceChangeListener;
import dev.onvoid.webrtc.media.MediaDevices;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.media.audio.*;
import dev.onvoid.webrtc.media.video.VideoTrack;
import dev.onvoid.webrtc.media.video.VideoTrackSink;
import komm.App;
import komm.api.json.GsonProvider;
import komm.audio.NotificationSounds;
import komm.config.UserSettings;
import komm.webrtc.audio.AudioLoopbackCapture;
import komm.webrtc.e2ee.VoiceE2ee;
import komm.webrtc.pipeline.MicCapture;
import komm.webrtc.pipeline.SoundboardReceiver;
import komm.webrtc.pipeline.UserAudioPipeline;
import komm.webrtc.pipeline.UserVoiceReceiver;
import komm.ui.notifications.CustomNotification;
import javafx.application.Platform;
import org.kordamp.ikonli.javafx.FontIcon;
import org.kordamp.ikonli.materialdesign2.MaterialDesignC;
import komm.websocket.InstallationWsClient;
import komm.websocket.messages.WsMessageType;
import komm.websocket.messages.payloads.voice.ChannelJoinPayload;
import komm.websocket.messages.payloads.voice.ChannelLeavePayload;
import komm.websocket.messages.payloads.voice.UserScreenSharePayload;
import komm.websocket.messages.payloads.voice.VoiceTokenPayload;
import komm.ui.screenshare.SourceSelection;
import livekit.LivekitModels;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages WebRTC voice communication via LiveKit SFU.
 *
 * Audio architecture (post-pipeline refactor):
 * ─────────────────────────────────────────────
 *  Capture path (send):
 *    javax.sound mic → UserAudioPipeline (AEC3 → RNNoise → AGC2 → WebRTC VAD gate)
 *    → CustomAudioSource.pushAudio() → Publisher PC → LiveKit
 *
 *  Playback path (receive):
 *    LiveKit → Subscriber PC → AudioTrackSink (UserVoiceReceiver / SoundboardReceiver)
 *    → javax.sound SourceDataLine → OS speaker
 *
 * The AudioDeviceModule is a HeadlessAudioDeviceModule: it opens no OS device, it only
 * runs the render thread that pulls decoded audio out of the subscriber PC and hands it
 * to the sinks (its own output is discarded). Both capture and speaker output are owned
 * by Komm — capture by UserAudioPipeline / MicCapture, output by the receivers — giving
 * full DSP and per-user volume control without any OS-level audio driver coupling.
 */
@Slf4j
public class WebrtcRoomClient {

    private static final String AUDIO_TRACK_CID        = "audio0";
    private static final String SOUNDBOARD_TRACK_CID   = "soundboard0";
    private static final String SCREEN_TRACK_CID       = "screen0";
    private static final String SCREEN_AUDIO_TRACK_CID = "screen-audio0";
    private static final String MIC_TEST_TRACK_CID     = "mictest0";
    private static final int    PUBLISH_PUSH_SAMPLES  = 480;   // 10 ms @ 48 kHz
    private static final int    PUBLISH_PUSH_BYTES    = PUBLISH_PUSH_SAMPLES * 2;

    private final Gson gson = GsonProvider.get();

    private InstallationWsClient wsClient;
    private LiveKitSignalingClient livekitSignaling;

    // ── WebRTC objects ────────────────────────────────────────────────────────
    private PeerConnectionFactory factory;
    private RTCPeerConnection publisherPc;
    private RTCPeerConnection subscriberPc;

    /**
     * Headless ADM: drives the receive side of every PeerConnection (it is the render
     * pump that feeds the AudioTrackSinks) without touching any real audio device.
     */
    private HeadlessAudioDeviceModule audioDeviceModule;
    /** Receives PCM pushed by UserAudioPipeline and presents it as a WebRTC audio track. */
    private CustomAudioSource customAudioSource;
    private volatile AudioTrack localAudioTrack;
    /** Separate track for soundboard audio — lets LiveKit drive speaking rings naturally. */
    private CustomAudioSource soundboardAudioSource;
    private AudioTrack soundboardTrack;
    /** Dedicated track carrying captured system audio while screen-sharing the full screen. */
    private CustomAudioSource screenAudioSource;
    private AudioTrack screenAudioTrack;
    /**
     * Dedicated track carrying the same processed mic audio as localAudioTrack, but never
     * touched by setMicrophoneMuted()/setSpeakerMuted() — used exclusively by the Audio
     * settings mic-test loopback so testing still works while muted/deafened in a real call.
     */
    private CustomAudioSource micTestAudioSource;
    private AudioTrack micTestAudioTrack;
    /** System-audio loopback capturer (WASAPI on Windows, PulseAudio on Linux). Non-null only while active. */
    private volatile AudioLoopbackCapture systemAudioCapture;
    /** True while system audio is actually being captured/sent for the current share. */
    private volatile boolean screenAudioActive = false;
    private DeviceChangeListener deviceChangeListener;

    // ── Custom DSP pipeline ───────────────────────────────────────────────────
    private UserAudioPipeline audioPipeline;

    // ── Mic test loopback (local WebRTC round-trip for "hear yourself") ──────
    private RTCPeerConnection micTestPubPc;
    private RTCPeerConnection micTestSubPc;
    private AudioTrack micTestRemoteTrack;
    private UserVoiceReceiver micTestReceiver;

    // ── Screen share ──────────────────────────────────────────────────────────
    private ScreenShareClient screenShareClient;

    // ── End-to-end encryption ─────────────────────────────────────────────────
    /**
     * The current call's E2EE session, or null when the installation runs the call
     * no call. Calls are never unencrypted. One per room join:
     * created in {@link #onVoiceTokenReceived}, closed with the peer connections.
     */
    private volatile VoiceE2ee e2ee;

    // ── State ─────────────────────────────────────────────────────────────────
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * Every channel lifecycle operation — join (token → connect), leave, and
     * server-forced move — runs on this single thread. The native peer connections
     * and the hardware ADM are NOT safe to tear down / rebuild from two threads at
     * once, which is exactly what happened on a fast channel switch: the FX thread
     * ran {@link #disconnectFromChannel()} while a LiveKit signalling thread ran
     * {@link #onVoiceTokenReceived} for the previous join — closing the same
     * RTCPeerConnection twice and calling initPlayout()/stopPlayout() concurrently,
     * which froze the app and then crashed the JVM in native code.
     */
    private volatile ExecutorService channelExecutor;

    // ── On-demand engine lifecycle ────────────────────────────────────────────
    // The engine (factory, headless ADM and its 10 ms render thread, DSP pipeline, codec probe,
    // libwebrtc's own threads) is started by the first voice join or mic test, not at login, and
    // released again IDLE_STOP_DELAY_MS after the last voice use. Its native memory and threads
    // used to stay allocated for the whole session even for users who never joined voice.
    private static final long IDLE_STOP_DELAY_MS = 90_000;
    /** Serialises an on-demand start against an idle stop. Never taken by channel-executor tasks. */
    private final Object lifecycleLock = new Object();
    /** True from the moment a start is queued until it has finished (guarded by lifecycleLock). */
    private boolean startPending = false;
    /** Bumped to cancel a scheduled idle stop. */
    private final java.util.concurrent.atomic.AtomicLong idleStopGeneration = new java.util.concurrent.atomic.AtomicLong();
    /** The settings mic test is open (it needs the engine even outside a channel). */
    private volatile boolean micTestActive = false;

    private volatile boolean micMuted    = false;
    @Getter private volatile boolean speakerMuted = false;
    private volatile String currentToken = null;

    private volatile String currentInputDeviceName  = null;
    private volatile String currentOutputDeviceName = null;

    @Getter private volatile UUID   currentServerId   = null;
    @Getter private volatile UUID   currentChannelId  = null;

    @Setter private volatile Runnable onConnectionStateChanged;
    /** Fired whenever the real screen-share state changes (Wayland: after the first frame). */
    @Setter private volatile Runnable onScreenShareStateChanged;

    private final CopyOnWriteArrayList<Runnable>     deviceListListeners    = new CopyOnWriteArrayList<>();

    /** Playback kind bound to a subscriber audio m-line. */
    private enum AudioSlotKind { MIC, SOUNDBOARD, SCREEN_AUDIO }

    /**
     * One subscriber audio m-line: the latest track wrapper and the sink playing it.
     * Keyed by transceiver mid — NOT by AudioTrack object or track id — because
     * webrtc-java hands out a fresh wrapper per onTrack (no equals/hashCode), and the
     * native track id is frozen at first negotiation, so neither survives the SFU
     * reusing an m-line when a user reconnects and re-publishes.
     */
    private record AudioSlot(AudioTrack track, AudioTrackSink sink, AudioSlotKind kind, UUID userId) {}
    private final ConcurrentHashMap<String, AudioSlot> audioSlotsByMid = new ConcurrentHashMap<>();

    /**
     * Audio m-lines whose current track SID → participant mapping had not arrived yet
     * when onTrack fired (the subscriber offer can beat the participant UPDATE when a
     * user reconnects). Re-processed when the UPDATE lands; played as an anonymous voice after 3s.
     */
    private final ConcurrentHashMap<String, AudioTrack> pendingAudioTracksByMid = new ConcurrentHashMap<>();

    /** userId → that user's screen-audio receiver. Active only while we are watching their stream. */
    private final ConcurrentHashMap<UUID, UserVoiceReceiver> userIdToScreenAudioReceiver = new ConcurrentHashMap<>();
    /** Users whose stream audio has been locally muted via the per-stream pill button. */
    private final java.util.Set<UUID> mutedStreamAudioUsers = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final ConcurrentHashMap<UUID, UserVoiceReceiver> userIdToMicReceiver = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, VideoTrack>     remoteVideoTracks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, VideoTrackSink> pendingSinks       = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String>         activeSinkByUser   = new ConcurrentHashMap<>();
    /** Last forwarding state sent to the SFU per remote video track SID (true = forwarded). */
    private final ConcurrentHashMap<String, Boolean>        videoForwarding    = new ConcurrentHashMap<>();
    /** Guards the remote-video maps above across the WS, FX and WebRTC threads. */
    private final Object videoLock = new Object();

    /** LiveKit can send subscriber offers back-to-back; they must be applied one at a
     *  time or the overlapping setRemoteDescription calls fail with wrong-state errors
     *  and that renegotiation (i.e. someone's new track) is silently lost. */
    private final java.util.ArrayDeque<RTCSessionDescription> subscriberOfferQueue = new java.util.ArrayDeque<>();
    private boolean subscriberOfferInFlight = false; // guarded by subscriberOfferQueue

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    private static ExecutorService newChannelExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "webrtc-channel-ops");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Makes sure the engine is (being) started, without blocking: the start runs as the first
     * task of the channel executor, so every channel op submitted after this call (a join's
     * token handling, a mic test's capture start…) runs once the engine is up, in order.
     */
    private void ensureStarted() {
        cancelIdleStop();
        synchronized (lifecycleLock) {
            if (running.get() || startPending) return;
            startPending = true;
            ExecutorService exec = newChannelExecutor();
            channelExecutor = exec;
            exec.execute(() -> {
                try {
                    start();
                } catch (Throwable t) {
                    log.error("[Voice] WebRTC engine failed to start", t);
                } finally {
                    synchronized (lifecycleLock) { startPending = false; }
                }
            });
        }
    }

    /** Releases the engine after {@link #IDLE_STOP_DELAY_MS} unless voice is used again before. */
    private void scheduleIdleStop() {
        long gen = idleStopGeneration.incrementAndGet();
        Thread.ofVirtual().name("webrtc-idle-stop").start(() -> {
            try {
                Thread.sleep(IDLE_STOP_DELAY_MS);
            } catch (InterruptedException e) {
                return;
            }
            synchronized (lifecycleLock) {
                if (idleStopGeneration.get() != gen || !running.get() || startPending) return;
                if (currentChannelId != null || micTestActive || publisherPc != null || subscriberPc != null) return;
                log.info("[Voice] No voice use for {} s — releasing the WebRTC engine", IDLE_STOP_DELAY_MS / 1000);
                shutdown(true);
            }
        });
    }

    private void cancelIdleStop() {
        idleStopGeneration.incrementAndGet();
    }

    public void start() {
        if (running.getAndSet(true)) return;

        // ensureStarted() runs this ON a fresh channel executor it already installed.
        if (channelExecutor == null) channelExecutor = newChannelExecutor();

        // Opt-in native WebRTC logging (set KOMM_WEBRTC_DEBUG=1). Forwards libwebrtc's
        // own RTC_LOG output — including the PipeWire/xdg-desktop-portal capturer — into
        // komm.log so we can see whether Wayland screen capture is actually delivering
        // frames. Off by default; the native logger is noisy.
        if (System.getenv("KOMM_WEBRTC_DEBUG") != null) {
            try {
                dev.onvoid.webrtc.logging.Logging.addLogSink(
                        dev.onvoid.webrtc.logging.Logging.Severity.INFO,
                        (severity, message) ->
                                log.info("[native/{}] {}", severity, message.strip()));
                dev.onvoid.webrtc.logging.Logging.logToDebug(
                        dev.onvoid.webrtc.logging.Logging.Severity.NONE);
                log.info("[ScreenShare] Native WebRTC logging enabled (KOMM_WEBRTC_DEBUG)");
            } catch (Throwable t) {
                log.warn("[ScreenShare] Could not enable native WebRTC logging: {}", t.getMessage());
            }
        }

        UserSettings us = UserSettings.getInstance();

        // Headless ADM — no OS device is opened. Its render thread must run for as long as
        // the factory lives, because that is what pulls decoded audio out of the subscriber
        // PC into the AudioTrackSinks (playout drives the receive side of every PC of the
        // factory). Capture is handled by UserAudioPipeline; the ADM never records.
        registerDeviceChangeListener();
        audioDeviceModule = new HeadlessAudioDeviceModule();
        audioDeviceModule.initPlayout();
        audioDeviceModule.startPlayout();

        // CustomAudioSource — receives processed PCM from our pipeline
        customAudioSource = new CustomAudioSource();

        // Single factory: headless ADM (render pump for the sinks) + no AudioProcessing (we handle DSP).
        // Video codecs are hardware-first (GPU encoder/decoder where the machine has one, the
        // software codec of the same name as automatic fallback); the screen share picks its
        // codec — and with it GPU vs CPU — per share, see VideoCodecChoice.
        PeerConnectionFactory.Builder factoryBuilder = PeerConnectionFactory.builder()
                .setAudioDeviceModule(audioDeviceModule);
        var videoEncoders = VideoCodecSupport.createEncoderFactory();
        if (videoEncoders != null) factoryBuilder.setVideoEncoderFactory(videoEncoders);
        var videoDecoders = VideoCodecSupport.createDecoderFactory();
        if (videoDecoders != null) factoryBuilder.setVideoDecoderFactory(videoDecoders);
        factory = factoryBuilder.build();
        localAudioTrack = factory.createAudioTrack(AUDIO_TRACK_CID, customAudioSource);
        // The UI may have muted the mic while we were still starting.
        localAudioTrack.setEnabled(!micMuted);

        soundboardAudioSource = new CustomAudioSource();
        soundboardTrack = factory.createAudioTrack(SOUNDBOARD_TRACK_CID, soundboardAudioSource);
        soundboardTrack.setEnabled(true);

        // Screen-audio track — always present (like soundboard) but silent until a full-screen
        // share with audio feeds it. Avoids any per-share audio renegotiation.
        screenAudioSource = new CustomAudioSource();
        screenAudioTrack = factory.createAudioTrack(SCREEN_AUDIO_TRACK_CID, screenAudioSource);
        screenAudioTrack.setEnabled(true);

        // Mic-test track — always enabled, deliberately never touched by mute/deafen, so the
        // Audio settings mic test still works while muted/deafened in a real channel.
        micTestAudioSource = new CustomAudioSource();
        micTestAudioTrack = factory.createAudioTrack(MIC_TEST_TRACK_CID, micTestAudioSource);
        micTestAudioTrack.setEnabled(true);

        // Create DSP pipeline with persisted settings
        audioPipeline = new UserAudioPipeline(
                customAudioSource,
                micTestAudioSource,
                us.isEchoCancellation(),
                us.isNoiseSuppression(),
                us.isAgcEnabled(),
                us.isVadEnabled(),
                us.getVadSensitivity(),
                us.getVadNoiseGateDb()
        );

        log.info("[Voice] WebRTC client started — custom DSP pipeline active");
    }

    /** Stops the engine for good (logout / app exit). A later join starts it again on demand. */
    public void stop() {
        cancelIdleStop();
        synchronized (lifecycleLock) {
            shutdown(false);
        }
    }

    /**
     * Disposes the engine. {@code keepDeviceListener}: the idle stop keeps the OS device-change
     * listener so an open Audio settings tab still sees hot-plugged devices.
     */
    private void shutdown(boolean keepDeviceListener) {
        if (!running.getAndSet(false)) {
            // A start may still be queued (requested a moment ago): drop it with its executor.
            ExecutorService pending = channelExecutor;
            channelExecutor = null;
            if (pending != null) pending.shutdownNow();
            return;
        }

        // Let any queued join/leave finish before we dispose the native objects it touches.
        ExecutorService exec = channelExecutor;
        channelExecutor = null;
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(5, TimeUnit.SECONDS)) exec.shutdownNow();
            } catch (InterruptedException e) {
                exec.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        stopMicTestLoopback(false);
        stopSystemAudioCapture();

        if (screenShareClient != null) {
            screenShareClient.dispose();
            screenShareClient = null;
        }

        // Disconnect signaling here in case disconnectFromChannel() was never called
        // (e.g. peer connection was not in CONNECTED state when the app closed).
        if (livekitSignaling != null) {
            livekitSignaling.disconnect();
            livekitSignaling = null;
        }

        closePeerConnections();
        closeE2ee();

        if (deviceChangeListener != null && !keepDeviceListener) {
            DeviceChangeListener l = deviceChangeListener;
            deviceChangeListener = null;
            try {
                onDeviceThread(() -> { MediaDevices.removeDeviceChangeListener(l); return null; });
            } catch (RuntimeException e) {
                log.debug("[Voice] Device listener removal failed: {}", e.getMessage());
            }
        }

        // Close pipeline (stops capture, disposes DSP modules)
        if (audioPipeline != null) {
            try { audioPipeline.close(); } catch (Exception e) { log.warn("[Voice] Pipeline close error", e); }
            audioPipeline = null;
        }

        localAudioTrack       = null;
        customAudioSource     = null;
        soundboardTrack       = null;
        soundboardAudioSource = null;
        screenAudioTrack      = null;
        screenAudioSource     = null;
        micTestAudioTrack     = null;
        micTestAudioSource    = null;

        if (audioDeviceModule != null) {
            try { audioDeviceModule.stopPlayout(); } catch (Throwable ignored) {}
        }
        if (factory != null) {
            factory.dispose();
            factory = null;
        }
        if (audioDeviceModule != null) {
            audioDeviceModule.dispose();
            audioDeviceModule = null;
        }

        log.info("[Voice] WebRTC client stopped");
    }

    public boolean isRunning() { return running.get(); }

    // ── Channel connect / disconnect ──────────────────────────────────────────

    /** Queues a channel lifecycle op on the single-threaded channel executor. */
    private void submitChannelOp(Runnable op) {
        ExecutorService exec = channelExecutor;
        if (exec == null) return;
        try {
            exec.submit(() -> {
                try {
                    op.run();
                } catch (Throwable t) {
                    log.error("[Voice] Channel op failed", t);
                }
            });
        } catch (RejectedExecutionException e) {
            log.debug("[Voice] Channel op rejected — client stopping");
        }
    }

    public void connectToChannel(UUID serverId, UUID channelId) {
        // First join of the session (or the first after an idle stop): the engine starts on the
        // channel executor while CHANNEL_JOIN goes out; the token's channel op queues behind it.
        ensureStarted();

        komm.api.InstallationConnection installation = App.getServices().installation();
        String signalUrl = installation.getLiveKitSignalUrl();
        javax.net.ssl.SSLContext sslContext = installation.getSslContext();
        this.wsClient         = installation.getWsClient();
        this.currentServerId  = serverId;
        this.currentChannelId = channelId;

        // Rapidly clicking between voice channels fires several CHANNEL_JOINs before any
        // is confirmed. The server answers each with a CHANNEL_TOKEN, in order. Only the
        // token for the channel we actually still want (the last one clicked) must drive
        // the WebRTC (re)connect — consuming an earlier token would connect us to a room
        // the server has already moved us out of. Tokens for superseded joins are dropped.
        wsClient.register(WsMessageType.CHANNEL_TOKEN, payload -> {
            VoiceTokenPayload voiceTokenPayload = gson.fromJson(payload, VoiceTokenPayload.class);
            UUID tokenChannelId = voiceTokenPayload.getChannelId();
            if (tokenChannelId != null && !tokenChannelId.equals(this.currentChannelId)) {
                log.info("[Voice] Ignoring CHANNEL_TOKEN for superseded join channelId={} (want {})",
                        tokenChannelId, this.currentChannelId);
                return;
            }
            wsClient.unregister(WsMessageType.CHANNEL_TOKEN);
            String token = voiceTokenPayload.getToken();
            submitChannelOp(() -> onVoiceTokenReceived(signalUrl, sslContext, token, channelId));
        });

        // Key exchange for the encrypted call; dispatched to whichever session is current
        // (each one ignores messages for another channel).
        wsClient.register(WsMessageType.E2EE_ANNOUNCE, payload -> {
            VoiceE2ee s = e2ee;
            if (s != null) s.onAnnounce(payload);
        });
        wsClient.register(WsMessageType.E2EE_KEY, payload -> {
            VoiceE2ee s = e2ee;
            if (s != null) s.onKey(payload);
        });

        wsClient.send(WsMessageType.CHANNEL_JOIN, ChannelJoinPayload.builder()
                .channelId(channelId)
                .micEnabled(App.getUser().isMicEnabled())
                .speakerEnabled(App.getUser().isSpeakerEnabled())
                .build());
    }

    /** Every sent frame is encrypted and every received one must decrypt. */
    public void onVoiceTokenReceived(String signalUrl, javax.net.ssl.SSLContext sslContext,
                                     String token, UUID channelId) {
        // A still-newer join was requested while this token sat in the executor queue —
        // its own token is coming, so don't waste a full connect on a channel we've left.
        if (channelId != null && !channelId.equals(this.currentChannelId)) {
            log.info("[Voice] Skipping stale voice-token connect for channelId={} (want {})",
                    channelId, this.currentChannelId);
            return;
        }
        // Tear down any existing session before setting up the new one.
        // This handles channel switches where disconnectFromChannel() was not
        // called explicitly (e.g. server-forced move to another channel).
        clearRemoteAudio();
        synchronized (videoLock) {
            pendingSinks.clear();
            activeSinkByUser.clear();
            remoteVideoTracks.clear();
            videoForwarding.clear();
        }
        if (screenShareClient != null) { screenShareClient.dispose(); screenShareClient = null; }
        if (livekitSignaling   != null) { livekitSignaling.disconnect(); livekitSignaling = null; }
        closePeerConnections();
        closeE2ee();
        if (audioPipeline != null) {
            audioPipeline.stopCapture();
            audioPipeline.getSoundboardMixer().stopAll();
            audioPipeline.getSoundboardMixer().setPublishCallback(null);
        }

        this.currentToken      = token;

        // E2EE session first: announcing our public key now lets the peers' keys arrive
        // while LiveKit is still connecting.
        if (channelId == null || App.getUser() == null) {
            log.warn("[E2EE] No channel or user, so no call: it could not be encrypted");
            return;
        }
        UUID selfId = App.getUser().getUserId();
        VoiceE2ee session = new VoiceE2ee(wsClient::send,
                voiceIdentity(currentServerId, channelId, selfId), channelId, selfId);
        e2ee = session;
        session.start();

        // The headless ADM keeps pumping across joins/leaves (started once in start()), so
        // there is no per-session playout stop/init cycle to race with peer-connection teardown.

        publisherPc  = factory.createPeerConnection(buildRTCConfiguration(), new PublisherObserver());
        subscriberPc = factory.createPeerConnection(buildRTCConfiguration(), new SubscriberObserver());

        addSendTransceiver(localAudioTrack, session);
        addSendTransceiver(soundboardTrack, session);
        addSendTransceiver(screenAudioTrack, session);

        RTCRtpTransceiverInit recvInit = new RTCRtpTransceiverInit();
        recvInit.direction = RTCRtpTransceiverDirection.RECV_ONLY;
        subscriberPc.addTransceiver(localAudioTrack, recvInit);

        livekitSignaling = new LiveKitSignalingClient();
        livekitSignaling.setEncrypted(session != null);

        // Wait for all three tracks to be acknowledged before creating the publisher offer,
        // so all are included in the initial SDP.
        java.util.Set<String> publishedCids = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
        java.util.concurrent.atomic.AtomicBoolean publisherOfferSent = new java.util.concurrent.atomic.AtomicBoolean(false);
        LiveKitSignalingClient signalingRef = livekitSignaling;

        livekitSignaling.setOnJoined(() -> {
            log.info("[Voice] LiveKit join complete — sending AddTrackRequests (mic + soundboard)");
            signalingRef.sendAddTrackRequest(AUDIO_TRACK_CID, "microphone",
                    LivekitModels.TrackType.AUDIO, LivekitModels.TrackSource.MICROPHONE);
            signalingRef.sendAddTrackRequest(SOUNDBOARD_TRACK_CID, "soundboard",
                    LivekitModels.TrackType.AUDIO, LivekitModels.TrackSource.MICROPHONE);
            signalingRef.sendAddTrackRequest(SCREEN_AUDIO_TRACK_CID, "screen_audio",
                    LivekitModels.TrackType.AUDIO, LivekitModels.TrackSource.SCREEN_SHARE_AUDIO);
            // Shares already running when we join: only receive the ones we watch.
            syncVideoForwarding();

            // Watchdog: if a TRACK_PUBLISHED ack is lost (e.g. it races the SFU cleaning
            // up a kicked duplicate session after an unclean reconnect), the all-acks
            // gate below never fires and this user would publish NOTHING — everyone else
            // can't hear them even though they hear everyone. Send the offer anyway.
            Thread.ofVirtual().start(() -> {
                try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                if (livekitSignaling == signalingRef && publisherOfferSent.compareAndSet(false, true)) {
                    log.warn("[Voice] Track publish acks incomplete after 5s (got {}) — sending publisher offer anyway",
                            publishedCids);
                    createAndSendPublisherOffer();
                }
            });
        });

        livekitSignaling.setOnTrackPublished(cid -> {
            publishedCids.add(cid);
            if (publishedCids.containsAll(java.util.Set.of(
                    AUDIO_TRACK_CID, SOUNDBOARD_TRACK_CID, SCREEN_AUDIO_TRACK_CID))) {
                signalingRef.setOnTrackPublished(null); // one-shot: prevents spurious re-trigger on screen0 ack
                if (publisherOfferSent.compareAndSet(false, true)) createAndSendPublisherOffer();
            }
        });

        livekitSignaling.setOnRefreshToken(newToken -> {
            log.debug("[Voice] Storing refreshed LiveKit token");
            this.currentToken = newToken;
        });

        livekitSignaling.setOnOffer(this::handleSubscriberOffer);

        livekitSignaling.setOnAnswer(remoteSdp -> {
            if (publisherPc != null) {
                publisherPc.setRemoteDescription(remoteSdp, new SetSessionDescriptionObserver() {
                    @Override public void onSuccess() {}
                    @Override public void onFailure(String e) {
                        log.error("[Publisher] setRemoteDescription (answer) failed: {}", e);
                    }
                });
            }
        });

        livekitSignaling.setOnRemoteIce((candidate, isPublisher) -> {
            if (isPublisher && publisherPc != null)       publisherPc.addIceCandidate(candidate);
            else if (!isPublisher && subscriberPc != null) subscriberPc.addIceCandidate(candidate);
        });

        livekitSignaling.setOnError(err -> log.error("[LiveKit] Signaling error: {}", err));

        // Signal connection died under us (dropped by a NAT/firewall, server restart, …):
        // without it no refresh tokens, speaker rings or participant changes arrive, so
        // rejoin the same channel instead of sitting in a half-working call.
        livekitSignaling.setOnConnectionLost(reason -> submitChannelOp(() ->
                reconnectAfterSignalLoss(signalingRef, signalUrl, sslContext, channelId, 1)));

        // A participant UPDATE just landed — re-process any audio m-lines that arrived
        // before their track SID → participant mapping (see handleRemoteAudioTrack).
        livekitSignaling.setOnParticipantsUpdated(() -> {
            pendingAudioTracksByMid.forEach((mid, t) -> {
                LiveKitSignalingClient s = livekitSignaling;
                if (s == null) return;
                String sid = s.getTrackSidForMid(mid);
                if (sid == null) sid = t.getId();
                boolean resolvable = s.getTrackParticipantId(sid) != null
                        || "soundboard".equals(s.getTrackName(sid));
                if (resolvable && pendingAudioTracksByMid.remove(mid) != null) {
                    handleRemoteAudioTrack(mid, t, false);
                }
            });
            // A share may have started (or a video track SID got mapped to its owner).
            syncVideoForwarding();
            attachWaitingSinks();
        });

        livekitSignaling.liveKitConnect(signalUrl, sslContext, token);

        screenShareClient = new ScreenShareClient(factory, publisherPc, livekitSignaling, session);
        screenShareClient.setOnSharingStateChanged(() -> {
            boolean sharing = screenShareClient.isSharing();
            if (!sharing && systemAudioCapture != null) {
                // A Wayland share can be aborted from inside ScreenShareClient (portal
                // picker cancelled/denied) — the system audio loopback started ahead of
                // the portal in startScreenShare() must not keep running in that case.
                stopSystemAudioCapture();
                screenAudioActive = false;
            }
            App.getServices().installation().getWsClient()
                    .send(WsMessageType.USER_SCREEN_SHARE, new UserScreenSharePayload(
                            App.getUser().getUserId(), sharing, sharing && screenAudioActive));

            // Let the UI (toolbar button) follow the *real* sharing state. On Wayland
            // this fires only once the portal produced the first frame, so the button
            // no longer lights up the instant "Start Sharing" is clicked.
            Runnable uiCb = onScreenShareStateChanged;
            if (uiCb != null) uiCb.run();
        });

        // Start custom mic capture → DSP pipeline → CustomAudioSource
        String inputDevice = UserSettings.getInstance().getInputDevice();
        audioPipeline.startCapture(inputDevice);

        // Carry current deafen state, output device, and saved volume into the freshly
        // started pipeline's soundboard player.  Volume must be applied here (not at
        // pipeline construction) because UserSettings is loaded after login, which
        // happens after WebrtcRoomClient.start() creates the pipeline.
        audioPipeline.getSoundboardMixer().setMonitorMuted(speakerMuted);
        audioPipeline.getSoundboardMixer().setOutputDevice(UserSettings.getInstance().getOutputDevice());
        audioPipeline.getSoundboardMixer().setVolume(UserSettings.getInstance().getSoundboardVolume());

        // Push each mixed soundboard frame into the dedicated WebRTC soundboard track so
        // LiveKit detects audio energy and fires SPEAKERS_CHANGED — driving the ring without
        // any client-side timer. The 20 ms mixer frame is split into two 10 ms WebRTC pushes.
        byte[] sbPush0 = new byte[PUBLISH_PUSH_BYTES];
        byte[] sbPush1 = new byte[PUBLISH_PUSH_BYTES];
        audioPipeline.getSoundboardMixer().setPublishCallback(bytes -> {
            CustomAudioSource src = soundboardAudioSource;
            if (src == null) return;
            System.arraycopy(bytes, 0,                  sbPush0, 0, PUBLISH_PUSH_BYTES);
            System.arraycopy(bytes, PUBLISH_PUSH_BYTES, sbPush1, 0, PUBLISH_PUSH_BYTES);
            src.pushAudio(sbPush0, 16, 48_000, 1, PUBLISH_PUSH_SAMPLES);
            src.pushAudio(sbPush1, 16, 48_000, 1, PUBLISH_PUSH_SAMPLES);
        });
    }

    /** Delays before each rejoin attempt with the last LiveKit token, after the signal connection is lost. */
    private static final long[] SIGNAL_REJOIN_DELAYS_MS = {0, 2_000, 5_000};

    /**
     * Rejoins {@code channelId} after its LiveKit signal connection was lost. Uses the
     * latest token LiveKit refreshed for us — no server round trip, no leave/join seen by
     * the others. If that keeps failing (e.g. the token expired while the machine slept),
     * asks the server for a fresh one via a normal CHANNEL_JOIN.
     *
     * @param lost the signaling client whose connection was lost; if it is no longer the
     *             current one, the user already left/switched or another rejoin won, so
     *             this attempt is dropped
     */
    private void reconnectAfterSignalLoss(LiveKitSignalingClient lost, String signalUrl,
                                          javax.net.ssl.SSLContext sslContext, UUID channelId,
                                          int attempt) {
        if (livekitSignaling != lost || channelId == null || !channelId.equals(currentChannelId)) return;

        String token = currentToken;
        if (token != null) {
            log.warn("[Voice] LiveKit signaling lost — rejoining channel {} (attempt {}/{})",
                    channelId, attempt, SIGNAL_REJOIN_DELAYS_MS.length);
            try {
                onVoiceTokenReceived(signalUrl, sslContext, token, channelId);
                return;
            } catch (RuntimeException e) {
                log.warn("[Voice] Rejoin attempt {} failed: {}", attempt, e.getMessage());
            }
        }

        LiveKitSignalingClient failed = livekitSignaling; // the attempt's own (never connected) client
        if (token != null && attempt < SIGNAL_REJOIN_DELAYS_MS.length) {
            CompletableFuture.delayedExecutor(SIGNAL_REJOIN_DELAYS_MS[attempt], TimeUnit.MILLISECONDS)
                    .execute(() -> submitChannelOp(() ->
                            reconnectAfterSignalLoss(failed, signalUrl, sslContext, channelId, attempt + 1)));
            return;
        }

        UUID serverId = currentServerId;
        if (serverId != null && channelId.equals(currentChannelId)) {
            log.warn("[Voice] Rejoining channel {} with a fresh token from the server", channelId);
            connectToChannel(serverId, channelId);
        }
    }

    public void disconnectFromChannel() {
        disconnectFromChannel(false);
    }

    /** @param silent no hang-up sound: switching channel (the connect sound follows) or closing the app */
    public void disconnectFromChannel(boolean silent) {
        // Clear the desired-channel markers immediately (UI guards read these on the FX
        // thread), then do the native teardown on the channel executor so it can never
        // overlap an in-flight onVoiceTokenReceived / server-forced move.
        UUID leaving = this.currentChannelId;
        this.currentChannelId = null;
        this.currentServerId  = null;
        if (leaving != null && !silent) NotificationSounds.play(NotificationSounds.Sound.VOICE_DISCONNECT);

        // Tell the server we're leaving now, on the caller's thread, so this ordinarily
        // precedes any CHANNEL_JOIN a channel switch is about to send (preserves the
        // server's VIEW_CHANNEL re-hide semantics for moved-into channels).
        if (wsClient != null && leaving != null) {
            wsClient.send(WsMessageType.CHANNEL_LEAVE, ChannelLeavePayload.builder()
                    .channelId(leaving)
                    .build());
        }

        submitChannelOp(this::doDisconnectFromChannel);
        scheduleIdleStop();
    }

    private void doDisconnectFromChannel() {
        stopSystemAudioCapture();

        // Stop custom capture pipeline first
        if (audioPipeline != null) {
            audioPipeline.stopCapture();
            audioPipeline.getSoundboardMixer().stopAll();
            // Disconnect the soundboard WebRTC publish path before tearing down the PC.
            audioPipeline.getSoundboardMixer().setPublishCallback(null);
        }
        clearRemoteAudio();

        // Detach remote video sinks (before clearing pendingSinks — the loop needs it)
        synchronized (videoLock) {
            for (Map.Entry<String, String> entry : activeSinkByUser.entrySet()) {
                VideoTrack track = remoteVideoTracks.get(entry.getValue());
                VideoTrackSink sink = pendingSinks.get(entry.getKey());
                if (track != null && sink != null) {
                    try { track.removeSink(sink); } catch (Throwable ignored) {}
                }
            }
            pendingSinks.clear();
            activeSinkByUser.clear();
            remoteVideoTracks.clear();
            videoForwarding.clear();
        }

        if (screenShareClient != null) {
            screenShareClient.dispose();
            screenShareClient = null;
        }

        if (livekitSignaling != null) {
            livekitSignaling.disconnect();
            livekitSignaling = null;
        }

        closePeerConnections();
        closeE2ee();
        currentToken = null;

        Runnable cb = onConnectionStateChanged;
        if (cb != null) cb.run();

        log.info("[Voice] Disconnected from channel");
    }

    public boolean isInChannel() {
        if (!running.get() || publisherPc == null) return false;
        RTCPeerConnectionState state = publisherPc.getConnectionState();
        return state == RTCPeerConnectionState.CONNECTED;
    }

    // ── Screen share public API ───────────────────────────────────────────────

    public void startScreenShare(SourceSelection selection) {
        if (!isInChannel()) { log.warn("[ScreenShare] Not in channel"); return; }
        if (screenShareClient == null) { log.warn("[ScreenShare] Client not initialized"); return; }

        // System audio is only offered for a full screen (not a single window) on a
        // supported platform (Windows process-loopback or Linux PulseAudio/PipeWire).
        // Start it BEFORE the video share so the share-state callback reports an
        // accurate audio flag.
        stopSystemAudioCapture();
        boolean wantAudio = selection.isAudioEnabled() && !selection.isWindow()
                && AudioLoopbackCapture.isSupported();
        if (wantAudio) {
            try {
                startSystemAudioCapture();
                screenAudioActive = true;
            } catch (Throwable t) {
                screenAudioActive = false;
                log.error("[ScreenShare] System audio capture failed: {}", t.getMessage(), t);
                Platform.runLater(() -> new CustomNotification(
                        "Audio Error",
                        "Couldn't capture system audio.",
                        new FontIcon(MaterialDesignC.CLOSE_CIRCLE_OUTLINE)).showNotification());
            }
        } else {
            screenAudioActive = false;
        }

        VideoCodecChoice codec = (selection.getCodec() != null ? selection.getCodec() : VideoCodecChoice.AUTO)
                .resolve();
        screenShareClient.startSharing(selection.getSourceId(), selection.isWindow(), selection.getQuality(), codec,
                selection.getContentMode());
    }

    public void stopScreenShare() {
        stopSystemAudioCapture();
        screenAudioActive = false;
        if (screenShareClient != null) screenShareClient.stopSharing();
    }

    /** True while we are actively capturing and sending system audio for the current share. */
    public boolean isScreenAudioActive() { return screenAudioActive; }

    private void startSystemAudioCapture() {
        AudioLoopbackCapture capture = AudioLoopbackCapture.create();
        capture.start(bytes -> {
            CustomAudioSource src = screenAudioSource;
            if (src != null) src.pushAudio(bytes, 16, 48_000, 1, 480);
        });
        systemAudioCapture = capture;
    }

    private void stopSystemAudioCapture() {
        AudioLoopbackCapture capture = systemAudioCapture;
        if (capture != null) {
            try { capture.stop(); } catch (Throwable t) {
                log.warn("[ScreenShare] Error stopping system audio capture: {}", t.getMessage());
            }
            systemAudioCapture = null;
        }
    }

    public boolean isScreenSharing() {
        return screenShareClient != null && screenShareClient.isSharing();
    }

    // ── Remote video subscription API ─────────────────────────────────────────

    public void subscribeToRemoteVideo(String userId, VideoTrackSink sink) {
        log.info("[RemoteVideo] Subscribing to video from userId={}", userId);
        synchronized (videoLock) {
            VideoTrackSink previous = pendingSinks.put(userId, sink);
            String previousTrack = activeSinkByUser.remove(userId);
            if (previous != null && previousTrack != null) {
                VideoTrack t = remoteVideoTracks.get(previousTrack);
                if (t != null) { try { t.removeSink(previous); } catch (Throwable ignored) {} }
            }
        }
        // Begin playing this user's screen audio (if any) now that we're watching them.
        setScreenAudioActiveForUser(userId, true);
        syncVideoForwarding();
        attachWaitingSinks();
    }

    public void unsubscribeRemoteVideo(String userId) {
        log.info("[RemoteVideo] Unsubscribing from video for userId={}", userId);
        synchronized (videoLock) {
            VideoTrackSink sink   = pendingSinks.remove(userId);
            String         trackId = activeSinkByUser.remove(userId);
            if (sink != null && trackId != null) {
                VideoTrack track = remoteVideoTracks.get(trackId);
                if (track != null) { try { track.removeSink(sink); } catch (Throwable ignored) {} }
            }
        }
        // Stop playing this user's screen audio once we stop watching.
        setScreenAudioActiveForUser(userId, false);
        syncVideoForwarding();
    }

    /**
     * Tells the SFU to forward only the screen shares we are watching. Every participant is
     * auto-subscribed to every track (auto_subscribe=1), so without this each person in the
     * channel would receive — and decode, at full resolution — every share, watched or not.
     * Disabling keeps the subscription (no renegotiation); re-enabling makes the SFU request a
     * key frame, so the picture appears right away. Cheap and idempotent: only changes are sent.
     */
    private void syncVideoForwarding() {
        LiveKitSignalingClient s = livekitSignaling;
        if (s == null || !s.isConnected()) return;
        List<String> enable = new ArrayList<>();
        List<String> disable = new ArrayList<>();
        synchronized (videoLock) {
            Map<String, String> owners = s.getRemoteVideoTrackOwners();
            videoForwarding.keySet().retainAll(owners.keySet());
            owners.forEach((sid, owner) -> {
                boolean forward = pendingSinks.containsKey(owner);
                Boolean last = videoForwarding.put(sid, forward);
                if (last == null || last != forward) (forward ? enable : disable).add(sid);
            });
        }
        if (!disable.isEmpty()) s.sendTrackDisabled(disable, true);
        if (!enable.isEmpty()) s.sendTrackDisabled(enable, false);
        if (!disable.isEmpty() || !enable.isEmpty()) {
            log.info("[RemoteVideo] Forwarding: on={} off={}", enable, disable);
        }
    }

    /**
     * Attaches every waiting sink to its streamer's current video track, matched by the
     * publishing participant (never "first track that arrived", which mixed up streams when
     * several people shared at once). Also moves a sink onto a streamer's re-published track
     * (e.g. after they changed codec), since that arrives under a new track SID.
     */
    private void attachWaitingSinks() {
        LiveKitSignalingClient s = livekitSignaling;
        if (s == null) return;
        synchronized (videoLock) {
            Map<String, String> owners = s.getRemoteVideoTrackOwners();
            for (Map.Entry<String, VideoTrackSink> e : pendingSinks.entrySet()) {
                String userId = e.getKey();
                String currentSid = null;
                for (Map.Entry<String, String> o : owners.entrySet()) {
                    if (userId.equals(o.getValue()) && remoteVideoTracks.containsKey(o.getKey())) {
                        currentSid = o.getKey();
                        break;
                    }
                }
                if (currentSid == null) continue; // not published / not arrived yet
                String attachedSid = activeSinkByUser.get(userId);
                if (currentSid.equals(attachedSid)) continue;
                if (attachedSid != null) {
                    VideoTrack old = remoteVideoTracks.get(attachedSid);
                    if (old != null) { try { old.removeSink(e.getValue()); } catch (Throwable ignored) {} }
                }
                attachSink(userId, currentSid, remoteVideoTracks.get(currentSid), e.getValue());
            }
        }
    }

    /** Activate/deactivate a remote user's screen-audio playback (independent of deafen). */
    private void setScreenAudioActiveForUser(String userId, boolean active) {
        try {
            UUID uid = UUID.fromString(userId);
            UserVoiceReceiver r = userIdToScreenAudioReceiver.get(uid);
            if (r != null) r.setActive(active && !mutedStreamAudioUsers.contains(uid));
        } catch (IllegalArgumentException ignored) {}
    }

    // ── Stream playback ───────────────────────────────────────────────────────

    /** How long watched streams are held back when smoother playback is on. */
    private static final double SMOOTH_PLAYBACK_DELAY_MS = 300;

    /** Turns smoother playback of watched streams on or off, for this call and the ones to come. */
    public void setSmoothStreamPlayback(boolean smooth) {
        UserSettings.getInstance().setSmoothStreamPlayback(smooth);
        submitChannelOp(this::applyStreamPlayoutDelay);
    }

    /**
     * Gives the jitter buffers of the incoming screen shares (video and their audio, so the two
     * stay together) the delay the setting asks for, and every other receiver WebRTC's own. Runs
     * on the channel executor, so the subscriber connection can't be closed underneath it.
     */
    private void applyStreamPlayoutDelay() {
        RTCPeerConnection pc = subscriberPc;
        if (pc == null) return;
        Double delay = UserSettings.getInstance().isSmoothStreamPlayback() ? SMOOTH_PLAYBACK_DELAY_MS : null;
        for (RTCRtpTransceiver transceiver : pc.getTransceivers()) {
            RTCRtpReceiver receiver = null;
            MediaStreamTrack track = null;
            try {
                String mid = transceiver.getMid();
                AudioSlot slot = mid == null ? null : audioSlotsByMid.get(mid);
                // These wrappers are our own; the ones set up in onTrack aren't touched by disposing them.
                receiver = transceiver.getReceiver();
                track = receiver.getTrack();
                boolean streamMedia = track instanceof VideoTrack
                        || (slot != null && slot.kind() == AudioSlotKind.SCREEN_AUDIO);
                receiver.setJitterBufferTarget(streamMedia ? delay : null);
            } catch (Throwable t) {
                log.warn("[Subscriber] Could not set the playout delay: {}", t.toString());
            } finally {
                if (track != null) { try { track.dispose(); } catch (Throwable ignored) {} }
                if (receiver != null) { try { receiver.dispose(); } catch (Throwable ignored) {} }
                try { transceiver.dispose(); } catch (Throwable ignored) {}
            }
        }
    }

    /** For a track that just arrived: only needed while smoother playback is on. */
    private void applyStreamPlayoutDelayToNewTrack() {
        if (UserSettings.getInstance().isSmoothStreamPlayback()) submitChannelOp(this::applyStreamPlayoutDelay);
    }

    // ── Internal WebRTC helpers ───────────────────────────────────────────────

    private void createAndSendPublisherOffer() {
        if (publisherPc == null) return;
        publisherPc.createOffer(new RTCOfferOptions(), new CreateSessionDescriptionObserver() {
            @Override
            public void onSuccess(RTCSessionDescription offer) {
                publisherPc.setLocalDescription(offer, new SetSessionDescriptionObserver() {
                    @Override public void onSuccess() {
                        livekitSignaling.sendPublisherOffer(offer);
                    }
                    @Override public void onFailure(String e) {
                        log.error("[Publisher] setLocalDescription failed: {}", e);
                    }
                });
            }
            @Override public void onFailure(String e) {
                log.error("[Publisher] createOffer failed: {}", e);
            }
        });
    }

    private void handleSubscriberOffer(RTCSessionDescription offer) {
        // Serialize offers: LiveKit sends one per subscription change and they can
        // arrive back-to-back (e.g. a user rejoining = old tracks removed + three new
        // tracks published). Overlapping setRemoteDescription/createAnswer cycles fail
        // with wrong-state errors and the lost renegotiation means someone's new track
        // never plays ("I can hear them but they can't hear me").
        synchronized (subscriberOfferQueue) {
            subscriberOfferQueue.add(offer);
            if (subscriberOfferInFlight) return;
            subscriberOfferInFlight = true;
        }
        processNextSubscriberOffer();
    }

    private void processNextSubscriberOffer() {
        RTCSessionDescription offer;
        synchronized (subscriberOfferQueue) {
            offer = subscriberOfferQueue.poll();
            if (offer == null) {
                subscriberOfferInFlight = false;
                return;
            }
        }
        RTCPeerConnection pc = subscriberPc;
        if (pc == null) {
            synchronized (subscriberOfferQueue) {
                subscriberOfferQueue.clear();
                subscriberOfferInFlight = false;
            }
            return;
        }
        pc.setRemoteDescription(offer, new SetSessionDescriptionObserver() {
            @Override
            public void onSuccess() {
                pc.createAnswer(new RTCAnswerOptions(), new CreateSessionDescriptionObserver() {
                    @Override
                    public void onSuccess(RTCSessionDescription answer) {
                        pc.setLocalDescription(answer, new SetSessionDescriptionObserver() {
                            @Override public void onSuccess() {
                                LiveKitSignalingClient s = livekitSignaling;
                                if (s != null) s.sendSubscriberAnswer(answer);
                                processNextSubscriberOffer();
                            }
                            @Override public void onFailure(String e) {
                                log.error("[Subscriber] setLocalDescription (answer) failed: {}", e);
                                processNextSubscriberOffer();
                            }
                        });
                    }
                    @Override public void onFailure(String e) {
                        log.error("[Subscriber] createAnswer failed: {}", e);
                        processNextSubscriberOffer();
                    }
                });
            }
            @Override public void onFailure(String e) {
                log.error("[Subscriber] setRemoteDescription failed: {}", e);
                processNextSubscriberOffer();
            }
        });
    }

    // ── PeerConnection observers ──────────────────────────────────────────────

    private class PublisherObserver implements PeerConnectionObserver {
        @Override public void onIceCandidate(RTCIceCandidate candidate) {
            if (livekitSignaling != null) livekitSignaling.sendIceCandidate(candidate, true);
        }
        @Override public void onConnectionChange(RTCPeerConnectionState state) {
            Runnable cb = onConnectionStateChanged;
            if (cb != null) cb.run();
        }
        @Override public void onIceCandidateError(RTCPeerConnectionIceErrorEvent e) {
            log.warn("[Publisher] ICE error: {}", e.getErrorText());
        }
        @Override public void onSignalingChange(RTCSignalingState s)       {}
        @Override public void onIceConnectionChange(RTCIceConnectionState s){}
        @Override public void onIceGatheringChange(RTCIceGatheringState s)  {}
        @Override public void onAddStream(MediaStream stream)               {}
        @Override public void onRemoveStream(MediaStream stream)            {}
        @Override public void onDataChannel(RTCDataChannel channel)         {}
        @Override public void onRenegotiationNeeded()                       {}
        @Override public void onRemoveTrack(RTCRtpReceiver receiver)        {}
        @Override public void onAddTrack(RTCRtpReceiver r, MediaStream[] s) {}
        @Override public void onTrack(RTCRtpTransceiver transceiver)        {}
    }

    private class SubscriberObserver implements PeerConnectionObserver {
        @Override public void onIceCandidate(RTCIceCandidate candidate) {
            if (livekitSignaling != null) livekitSignaling.sendIceCandidate(candidate, false);
        }
        @Override public void onTrack(RTCRtpTransceiver transceiver) {
            RTCRtpReceiver receiver = transceiver.getReceiver();
            MediaStreamTrack track = receiver.getTrack();
            String mid = transceiver.getMid();
            log.debug("[Subscriber] onTrack: kind={} mid={} id={}", track.getKind(), mid, track.getId());

            // Encrypted call: decrypt every frame before the decoder; one that doesn't
            // authenticate is dropped. The transform belongs to the native receiver, so a
            // re-used m-line just gets a fresh one. Video asks for a key frame once frames
            // decrypt again after a gap (the wrapper is kept for that, never disposed).
            VoiceE2ee session = e2ee;
            if (session == null) return; // the call is closing: nothing is played without a decryptor
            if (track instanceof VideoTrack) {
                receiver.setTransform(session.createDecryptor(receiver::requestKeyFrame));
            } else {
                receiver.setTransform(session.createDecryptor());
            }

            if (track instanceof AudioTrack remoteTrack) {
                handleRemoteAudioTrack(mid != null ? mid : "track:" + remoteTrack.getId(), remoteTrack, false);

            } else if (track instanceof VideoTrack videoTrack) {
                // Prefer the SID negotiated on this m-line: track.getId() goes stale when
                // the SFU reuses the m-line for a re-published stream.
                String sidForMid = livekitSignaling != null && mid != null
                        ? livekitSignaling.getTrackSidForMid(mid) : null;
                String trackId = sidForMid != null ? sidForMid : videoTrack.getId();
                synchronized (videoLock) {
                    remoteVideoTracks.put(trackId, videoTrack);
                    // Re-send the forwarding state now that the subscription really exists.
                    videoForwarding.remove(trackId);
                }
                log.info("[Subscriber] Remote video track arrived: id={} owner={}", trackId,
                        livekitSignaling != null ? livekitSignaling.getTrackParticipantId(trackId) : null);
                syncVideoForwarding();
                attachWaitingSinks();
                applyStreamPlayoutDelayToNewTrack();
            }
        }
        @Override public void onIceConnectionChange(RTCIceConnectionState state) {
            log.debug("[Subscriber] ICE state: {}", state);
        }
        @Override public void onConnectionChange(RTCPeerConnectionState state) {
            log.debug("[Subscriber] Connection state: {}", state);
        }
        @Override public void onRenegotiationNeeded() {
            log.debug("[Subscriber] Renegotiation needed — waiting for LiveKit offer");
        }
        @Override public void onIceCandidateError(RTCPeerConnectionIceErrorEvent e) {
            log.warn("[Subscriber] ICE error: {}", e.getErrorText());
        }
        @Override public void onSignalingChange(RTCSignalingState s)        {}
        @Override public void onIceGatheringChange(RTCIceGatheringState s)  {}
        @Override public void onAddStream(MediaStream stream)               {}
        @Override public void onRemoveStream(MediaStream stream)            {}
        @Override public void onDataChannel(RTCDataChannel channel)         {}
        @Override public void onRemoveTrack(RTCRtpReceiver receiver)        {}
        @Override public void onAddTrack(RTCRtpReceiver r, MediaStream[] s) {}
    }

    // ── Remote audio routing ──────────────────────────────────────────────────

    /**
     * Classifies the audio track on a subscriber m-line (soundboard / screen audio /
     * mic) and attaches the appropriate volume-controlled receiver, replacing whatever
     * receiver the m-line previously had (m-lines get reused by the SFU when a user
     * reconnects and re-publishes — leaving the old receiver attached plays the voice
     * doubled).
     *
     * The current track SID is resolved via mid → msid from the latest subscriber
     * offer, never via remoteTrack.getId() (frozen at first negotiation, goes stale on
     * m-line reuse). The SID → participant mapping arrives over the signal WebSocket
     * (JOIN / participant UPDATE) and can land after the track does; in that case the
     * m-line is parked in {@link #pendingAudioTracksByMid} and re-processed once the
     * mapping arrives, so the listener's saved per-user volume is always applied.
     *
     * @param allowUnmapped when true (timeout fallback), an unmappable track is played
     *                      as an anonymous voice (100% volume) instead of being parked again.
     */
    private void handleRemoteAudioTrack(String mid, AudioTrack remoteTrack, boolean allowUnmapped) {
        LiveKitSignalingClient signaling = livekitSignaling;
        String trackSid = signaling != null ? signaling.getTrackSidForMid(mid) : null;
        if (trackSid == null) trackSid = remoteTrack.getId();
        String trackName = signaling != null ? signaling.getTrackName(trackSid) : null;
        String identity  = signaling != null ? signaling.getTrackParticipantId(trackSid) : null;

        if (identity == null && !"soundboard".equals(trackName) && !allowUnmapped) {
            // Mapping hasn't arrived yet — park the m-line until the participant UPDATE
            // lands. If it still has a receiver from its previous track, keep playing
            // through it (almost always the same user re-publishing); otherwise nothing is
            // attached, so the track stays silent while we wait. A timeout guards against
            // the mapping never arriving so audio is never lost.
            pendingAudioTracksByMid.put(mid, remoteTrack);
            log.info("[Subscriber] Audio m-line {} (sid={}) has no participant mapping yet — deferring", mid, trackSid);
            Thread.ofVirtual().start(() -> {
                try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                AudioTrack pending = pendingAudioTracksByMid.remove(mid);
                if (pending != null) {
                    log.warn("[Subscriber] Participant mapping for m-line {} never arrived — falling back", mid);
                    handleRemoteAudioTrack(mid, pending, true);
                }
            });
            return;
        }

        UUID participantId = null;
        if (identity != null) {
            try { participantId = UUID.fromString(identity); } catch (IllegalArgumentException ignored) {}
        }

        AudioSlot newSlot;
        if ("soundboard".equals(trackName)) {
            // Play soundboard audio through the WebRTC track just like mic audio —
            // this keeps all listeners in perfect sync with the sender's real-time
            // stream. The sender hears their own sound locally via SoundboardMixer
            // (LiveKit never echoes a publisher's own tracks back to them).
            SoundboardReceiver receiver = new SoundboardReceiver(
                    UserSettings.getInstance().getSoundboardVolume(),
                    UserSettings.getInstance().getOutputDevice());
            if (speakerMuted) receiver.setActive(false);
            remoteTrack.addSink(receiver, AudioDataAccess.REUSED);
            newSlot = new AudioSlot(remoteTrack, receiver, AudioSlotKind.SOUNDBOARD, participantId);
            log.info("[Subscriber] Remote soundboard track connected: mid={} sid={}", mid, trackSid);
        } else if ("screen_audio".equals(trackName)) {
            // System audio from a remote user's full-screen share. Like the video stream,
            // this only plays while we are actually WATCHING that user's stream — it stays
            // muted for channel members who haven't opened the stream. Activated/deactivated
            // by subscribeToRemoteVideo / unsubscribeRemoteVideo.
            boolean watching = identity != null && pendingSinks.containsKey(identity);
            boolean streamMuted = participantId != null && mutedStreamAudioUsers.contains(participantId);
            float savedStreamVol = participantId != null
                    ? UserSettings.getInstance().getStreamVolume(participantId) : 1.0f;
            UserVoiceReceiver receiver = new UserVoiceReceiver(
                    savedStreamVol, UserSettings.getInstance().getOutputDevice());
            receiver.setActive(watching && !streamMuted);
            remoteTrack.addSink(receiver, AudioDataAccess.REUSED);
            if (participantId != null) {
                UserVoiceReceiver old = userIdToScreenAudioReceiver.put(participantId, receiver);
                closeReplacedUserReceiver(old, receiver);
            }
            newSlot = new AudioSlot(remoteTrack, receiver, AudioSlotKind.SCREEN_AUDIO, participantId);
            log.info("[Subscriber] Remote screen-audio track connected: mid={} userId={} watching={}",
                    mid, participantId, watching);
        } else if (participantId != null) {
            // Route mic track through UserVoiceReceiver for per-user volume control.
            float savedVol = UserSettings.getInstance().getUserVolume(participantId);
            UserVoiceReceiver receiver = new UserVoiceReceiver(
                    savedVol, UserSettings.getInstance().getOutputDevice());
            if (speakerMuted) receiver.setActive(false);
            remoteTrack.addSink(receiver, AudioDataAccess.REUSED);
            UserVoiceReceiver old = userIdToMicReceiver.put(participantId, receiver);
            closeReplacedUserReceiver(old, receiver);
            newSlot = new AudioSlot(remoteTrack, receiver, AudioSlotKind.MIC, participantId);
            log.info("[Subscriber] Remote mic track connected: mid={} userId={} volume={}",
                    mid, participantId, savedVol);
        } else {
            AudioSlot existing = audioSlotsByMid.get(mid);
            if (existing != null && existing.sink() != null) {
                // Reused m-line that still has a volume-controlled receiver — keep it
                // rather than double-playing the track.
                log.warn("[Subscriber] Unmapped audio m-line {} already has a receiver — keeping it", mid);
                return;
            }
            // Fallback when participant mapping is unavailable: play it as an anonymous
            // voice at 100% so audio is never lost. No per-user volume (unknown user).
            UserVoiceReceiver receiver = new UserVoiceReceiver(
                    1.0f, UserSettings.getInstance().getOutputDevice());
            if (speakerMuted) receiver.setActive(false);
            remoteTrack.addSink(receiver, AudioDataAccess.REUSED);
            newSlot = new AudioSlot(remoteTrack, receiver, AudioSlotKind.MIC, null);
            log.warn("[Subscriber] Audio m-line {} has no participant mapping, playing anonymously: sid={}", mid, trackSid);
        }

        AudioSlot prev = audioSlotsByMid.put(mid, newSlot);
        if (prev != null && prev.sink() != null && prev.sink() != newSlot.sink()) {
            // The m-line's previous receiver (from before the reconnect) must be
            // detached or both would play at once — the "doubled voice" bug.
            closeSlotSink(prev);
            if (prev.sink() instanceof UserVoiceReceiver uvr) {
                userIdToMicReceiver.values().remove(uvr);
                userIdToScreenAudioReceiver.values().remove(uvr);
            }
        }
        // Which m-lines carry stream audio is only known from here on.
        applyStreamPlayoutDelayToNewTrack();
    }

    /** Detaches and closes the sink of an audio slot. Safe on any thread; idempotent. */
    private void closeSlotSink(AudioSlot slot) {
        if (slot == null || slot.sink() == null) return;
        try { slot.track().removeSink(slot.sink()); } catch (Throwable ignored) {}
        if (slot.sink() instanceof AutoCloseable c) {
            try { c.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * Closes the receiver a user's previous connection left behind on another m-line
     * (its track is dead after a reconnect) and drops that slot, so setUserVolume &co.
     * never target a stale sink and the dead line is freed.
     */
    private void closeReplacedUserReceiver(UserVoiceReceiver old, UserVoiceReceiver current) {
        if (old == null || old == current) return;
        audioSlotsByMid.entrySet().removeIf(e -> {
            if (e.getValue().sink() != old) return false;
            closeSlotSink(e.getValue());
            return true;
        });
        old.close(); // in case it was not registered in any slot
    }

    /** Tears down all subscriber audio playback state (receivers, slots, userId maps). */
    private void clearRemoteAudio() {
        audioSlotsByMid.values().forEach(this::closeSlotSink);
        audioSlotsByMid.clear();
        pendingAudioTracksByMid.clear();
        userIdToScreenAudioReceiver.clear();
        userIdToMicReceiver.clear();
        mutedStreamAudioUsers.clear();
        synchronized (subscriberOfferQueue) {
            subscriberOfferQueue.clear();
            subscriberOfferInFlight = false;
        }
    }

    // ── Remote video helpers ──────────────────────────────────────────────────

    private void attachSink(String userId, String trackId, VideoTrack track, VideoTrackSink sink) {
        track.addSink(sink);
        activeSinkByUser.put(userId, trackId);
        log.info("[RemoteVideo] Sink attached: userId={} trackId={}", userId, trackId);
    }


    // ── Audio controls ────────────────────────────────────────────────────────

    public void setMicrophoneMuted(boolean muted) {
        this.micMuted = muted;
        if (localAudioTrack != null) localAudioTrack.setEnabled(!muted);
    }

    public boolean isMicrophoneMuted() { return micMuted; }

    public void setSpeakerMuted(boolean muted) {
        this.speakerMuted = muted;
        audioSlotsByMid.values().forEach(slot -> {
            switch (slot.kind()) {
                case MIC          -> ((UserVoiceReceiver) slot.sink()).setActive(!muted);
                case SOUNDBOARD   -> ((SoundboardReceiver) slot.sink()).setActive(!muted);
                case SCREEN_AUDIO -> {} // watch-state controlled, independent of deafen
            }
        });
        if (audioPipeline != null) audioPipeline.getSoundboardMixer().setMonitorMuted(muted);
    }

    /** Mute/unmute a specific user's screen-share audio stream independently of deafen. */
    public void setStreamAudioMuted(String userId, boolean muted) {
        try {
            UUID uid = UUID.fromString(userId);
            if (muted) mutedStreamAudioUsers.add(uid);
            else mutedStreamAudioUsers.remove(uid);
            UserVoiceReceiver r = userIdToScreenAudioReceiver.get(uid);
            if (r != null) r.setActive(!muted && pendingSinks.containsKey(userId));
        } catch (IllegalArgumentException ignored) {}
    }

    /** Sets the local-only playback volume for a specific remote user's screen-share audio (0.0–2.0). */
    public void setStreamAudioVolume(String userId, float volume) {
        try {
            UUID uid = UUID.fromString(userId);
            float v = Math.max(0f, Math.min(2.0f, volume));
            UserVoiceReceiver r = userIdToScreenAudioReceiver.get(uid);
            if (r != null) r.setVolume(v);
            UserSettings.getInstance().setStreamVolume(uid, v);
        } catch (IllegalArgumentException ignored) {}
    }

    /** Returns the saved local volume for a remote user's screen-share audio (default 1.0 = 100%). */
    public float getStreamAudioVolume(String userId) {
        try {
            return UserSettings.getInstance().getStreamVolume(UUID.fromString(userId));
        } catch (IllegalArgumentException ignored) {
            return 1.0f;
        }
    }

    // ── Soundboard ────────────────────────────────────────────────────────────

    /**
     * Play decoded mono-48 kHz PCM locally (per-listener volume). Replaying the same
     * {@code key} restarts that sound; different keys overlap. No-op while deafened.
     */
    public void playSoundboard(String key, short[] pcm) {
        if (audioPipeline != null) audioPipeline.getSoundboardMixer().play(key, pcm);
    }

    /** Stop every soundboard currently playing locally. */
    public void stopSoundboards() {
        if (audioPipeline != null) audioPipeline.getSoundboardMixer().stopAll();
    }

    /** Stop the locally-playing sounds that were triggered by the given user. */
    public void stopSoundboardsBy(java.util.UUID userId) {
        if (audioPipeline != null) audioPipeline.getSoundboardMixer().stopByKeyPrefix(userId + ":");
    }

    /** Soundboard volume (0.0–1.0). Controls local monitor (sender) and received track gain (subscribers). */
    public void setSoundboardVolume(float volume) {
        float v = Math.max(0f, Math.min(1.0f, volume));
        if (audioPipeline != null) audioPipeline.getSoundboardMixer().setVolume(v);
        audioSlotsByMid.values().forEach(slot -> {
            if (slot.sink() instanceof SoundboardReceiver r) r.setVolume(v);
        });
        UserSettings.getInstance().setSoundboardVolume(v);
    }

    // ── Per-user voice volume ─────────────────────────────────────────────────

    /**
     * Sets the local-only playback volume for a specific remote user's mic (0.0–2.0).
     * Persisted to UserSettings so it is restored on reconnect or next session.
     */
    public void setUserVolume(UUID userId, float volume) {
        float v = Math.max(0f, Math.min(2.0f, volume));
        UserVoiceReceiver receiver = userIdToMicReceiver.get(userId);
        if (receiver != null) receiver.setVolume(v);
        UserSettings.getInstance().setUserVolume(userId, v);
    }

    /** Returns the saved local volume for a remote user (default 1.0 = 100%). */
    public float getUserVolume(UUID userId) {
        return UserSettings.getInstance().getUserVolume(userId);
    }

    // ── Device management ─────────────────────────────────────────────────────

    /**
     * Returns input device names from javax.sound (since we capture via MicCapture).
     */
    public List<String> getInputDevices() {
        return MicCapture.listInputDevices();
    }

    /**
     * Returns output device names from the hardware ADM (playout still uses WebRTC ADM).
     */
    public List<String> getOutputDevices() {
        List<String> names = new ArrayList<>();
        names.add("Default");
        onDeviceThread(() -> MediaDevices.getAudioRenderDevices()).stream()
                .map(AudioDevice::getName).forEach(names::add);
        return Collections.unmodifiableList(names);
    }

    /**
     * Hot-swap the microphone device. Forwards to UserAudioPipeline which manages
     * the javax.sound capture line; no reconnection required.
     */
    public void changeInputDevice(String deviceName) {
        if (deviceName == null || deviceName.equals(currentInputDeviceName)) return;
        currentInputDeviceName = deviceName;
        UserSettings.getInstance().setInputDevice(deviceName);
        if (audioPipeline != null) audioPipeline.changeInputDevice(deviceName);
    }

    /**
     * Hot-swap the speaker device. Playback lives in the receivers' (and the soundboard
     * mixer's) own lines, so each one just reopens on the new device — the headless ADM
     * has no device to move.
     */
    public void changeOutputDevice(String deviceName) {
        if (deviceName == null || deviceName.equals(currentOutputDeviceName)) return;
        currentOutputDeviceName = deviceName;
        UserSettings.getInstance().setOutputDevice(deviceName);
        if (audioPipeline != null) audioPipeline.getSoundboardMixer().setOutputDevice(deviceName);
        audioSlotsByMid.values().forEach(slot -> {
            if (slot.sink() instanceof SoundboardReceiver r)      r.setOutputDevice(deviceName);
            else if (slot.sink() instanceof UserVoiceReceiver r)  r.setOutputDevice(deviceName);
        });
    }

    // The saved device names are restored by registerDeviceChangeListener(), which used to run at
    // login with the engine start; the engine now starts on demand, so the getters do it on first use.
    public String getCurrentInputDevice() {
        if (currentInputDeviceName == null) registerDeviceChangeListener();
        return currentInputDeviceName;
    }
    public String getCurrentOutputDevice() {
        if (currentOutputDeviceName == null) registerDeviceChangeListener();
        return currentOutputDeviceName;
    }

    public void addDeviceListListener(Runnable listener) {
        deviceListListeners.add(listener);
        registerDeviceChangeListener(); // hot-plug events even while the engine is not started
    }
    public void removeDeviceListListener(Runnable listener) { deviceListListeners.remove(listener); }

    // ── DSP pipeline toggles (hot-swap, no reconnect needed) ─────────────────

    public void setEchoCancellation(boolean enabled) {
        if (audioPipeline != null) audioPipeline.setAecEnabled(enabled);
        UserSettings.getInstance().setEchoCancellation(enabled);
    }

    public void setNoiseSuppression(boolean enabled) {
        if (audioPipeline != null) audioPipeline.setNsEnabled(enabled);
        UserSettings.getInstance().setNoiseSuppression(enabled);
    }

    public void setAutoGainControl(boolean enabled) {
        if (audioPipeline != null) audioPipeline.setAgcEnabled(enabled);
        UserSettings.getInstance().setAgcEnabled(enabled);
    }

    public void setVadEnabled(boolean enabled) {
        if (audioPipeline != null) audioPipeline.setVadEnabled(enabled);
        UserSettings.getInstance().setVadEnabled(enabled);
    }

    public void setVadThreshold(float threshold) {
        if (audioPipeline != null) audioPipeline.setVadThreshold(threshold);
        UserSettings.getInstance().setVadSensitivity(threshold);
    }

    public void setVadNoiseGate(float db) {
        if (audioPipeline != null) audioPipeline.setVadNoiseGateDb(db);
        UserSettings.getInstance().setVadNoiseGateDb(db);
    }

    /** Human-readable status of the WebRTC VAD ("ready", "load failed", etc.) */
    public String getVadStatus() {
        return audioPipeline != null ? audioPipeline.getVadStatus() : "Pipeline not started";
    }

    /** True once the WebRTC VAD is created and functional. */
    public boolean isVadModelReady() {
        return audioPipeline != null && audioPipeline.isVadModelReady();
    }

    /** Human-readable noise suppressor backend ("RNNoise (native, 48 kHz)" or "WebRTC NS (RNNoise unavailable)"). */
    public String getNsBackend() {
        return audioPipeline != null ? audioPipeline.getNsBackend() : "";
    }

    // ── Mic level test (Audio settings UI) ────────────────────────────────────

    /** True while the DSP pipeline is actively capturing — either in a live channel or a UI-driven test. */
    public boolean isCapturingAudio() {
        return audioPipeline != null && audioPipeline.isCapturing();
    }

    /**
     * Starts a temporary capture for the microphone-level meter in the Audio settings UI,
     * unless the pipeline is already capturing (e.g. the user is in a voice channel).
     * Returns true if this call actually started capture, in which case the caller is
     * responsible for calling {@link #stopMicTest()} once the meter is no longer shown.
     */
    public boolean startMicTestIfIdle() {
        micTestActive = true;
        cancelIdleStop();
        UserAudioPipeline pipeline = audioPipeline;
        if (pipeline != null && pipeline.isCapturing()) return false;
        if (pipeline == null) {
            // Engine not started (never joined voice, or released while idle): start it and
            // begin the test capture once it is up — queued, so it keeps its order with stopMicTest.
            ensureStarted();
            submitChannelOp(() -> {
                UserAudioPipeline p = audioPipeline;
                if (micTestActive && p != null && !p.isCapturing()) {
                    p.startCapture(UserSettings.getInstance().getInputDevice());
                }
            });
            return true;
        }
        pipeline.startCapture(UserSettings.getInstance().getInputDevice());
        return true;
    }

    /** Stops a capture previously started by {@link #startMicTestIfIdle()}. */
    public void stopMicTest() {
        if (channelExecutor != null) {
            // Behind a test capture start that may still be queued.
            submitChannelOp(() -> { if (audioPipeline != null) audioPipeline.stopCapture(); });
        } else if (audioPipeline != null) {
            audioPipeline.stopCapture();
        }
    }

    /** Current mic level (post NS/AGC) as RMS in [0, 1] — what the VAD gate actually sees. */
    public float   getMicLevelRms() { return audioPipeline != null ? audioPipeline.postProcessRms : 0f; }
    /** Share of the last frame flagged as speech (0, 0.5 or 1). */
    public float   getVadProbability() { return audioPipeline != null ? audioPipeline.vadProbability : 0f; }
    /** True while the VAD gate is open, i.e. audio is currently being transmitted. */
    public boolean isVadSpeaking()  { return audioPipeline != null && audioPipeline.vadActive; }

    /**
     * Hot-swaps the capture device for live preview during a mic test, without persisting it to
     * {@link UserSettings}. Safe to call even against a real channel's ongoing capture (i.e.
     * when {@link #startMicTestIfIdle()} returned {@code false}) as long as the caller has
     * force-muted first, since it otherwise switches the actual live capture that channel is
     * using — {@link #changeInputDevice(String)} is the persisting equivalent, applied on Save.
     */
    public void previewInputDeviceForTest(String deviceName) {
        if (audioPipeline != null) audioPipeline.changeInputDevice(deviceName);
    }

    /**
     * Hot-swaps the mic-test loopback's own playback device for live preview. Never touches
     * {@link UserSettings} or the app's real speaker output — no-op if no test is active.
     */
    public void previewMicTestOutputDevice(String deviceName) {
        if (micTestReceiver != null) micTestReceiver.setOutputDevice(deviceName);
    }

    /**
     * Starts a local "hear yourself" loopback for the Audio settings mic test: two peer
     * connections wired directly to each other within this process (no signaling server, no
     * STUN needed since both ends are local), so the outgoing mic track is actually
     * Opus-encoded, decoded, and played back through the same jitter-buffered pipeline used
     * for real remote voices. A raw local PCM player sounds choppy because it lacks that
     * jitter smoothing — this reuses the real thing instead.
     * <p>
     * Uses {@code micTestAudioTrack} rather than {@code localAudioTrack} — a dedicated track
     * carrying the same processed audio that is never disabled by mute/deafen, so the test
     * still works even while muted/deafened in a real channel (same as Discord's own mic test,
     * which forces you into mute+deafen but still lets you hear yourself). This never touches
     * {@code publisherPc}, so it cannot interfere with an active voice channel connection.
     */
    public void startMicTestLoopback() {
        micTestActive = true;
        cancelIdleStop();
        if (factory == null || micTestAudioTrack == null) {
            // The engine is still starting (startMicTestIfIdle requested it): build the
            // loopback once it is up.
            boolean starting;
            synchronized (lifecycleLock) { starting = startPending; }
            if (starting) submitChannelOp(this::startMicTestLoopbackNow);
            return;
        }
        startMicTestLoopbackNow();
    }

    private void startMicTestLoopbackNow() {
        if (factory == null || micTestAudioTrack == null || !micTestActive) return;
        stopMicTestLoopback(false);
        micTestActive = true;

        micTestPubPc = factory.createPeerConnection(new RTCConfiguration(), new MicTestLoopbackObserver(true));
        micTestSubPc = factory.createPeerConnection(new RTCConfiguration(), new MicTestLoopbackObserver(false));

        RTCRtpTransceiverInit sendInit = new RTCRtpTransceiverInit();
        sendInit.direction = RTCRtpTransceiverDirection.SEND_ONLY;
        micTestPubPc.addTransceiver(micTestAudioTrack, sendInit);

        RTCRtpTransceiverInit recvInit = new RTCRtpTransceiverInit();
        recvInit.direction = RTCRtpTransceiverDirection.RECV_ONLY;
        micTestSubPc.addTransceiver(micTestAudioTrack, recvInit);

        micTestPubPc.createOffer(new RTCOfferOptions(), new CreateSessionDescriptionObserver() {
            @Override public void onSuccess(RTCSessionDescription offer) {
                RTCPeerConnection pub = micTestPubPc;
                if (pub == null) return;
                pub.setLocalDescription(offer, new SetSessionDescriptionObserver() {
                    @Override public void onSuccess() { relayOfferToSubscriber(offer); }
                    @Override public void onFailure(String e) { log.error("[MicTest] pub setLocalDescription failed: {}", e); }
                });
            }
            @Override public void onFailure(String e) { log.error("[MicTest] createOffer failed: {}", e); }
        });

        if (audioPipeline != null) audioPipeline.setMicTestFeed(true);
        log.info("[MicTest] Local loopback peer connections created");
    }

    private void relayOfferToSubscriber(RTCSessionDescription offer) {
        RTCPeerConnection sub = micTestSubPc;
        if (sub == null) return;
        sub.setRemoteDescription(offer, new SetSessionDescriptionObserver() {
            @Override public void onSuccess() {
                sub.createAnswer(new RTCAnswerOptions(), new CreateSessionDescriptionObserver() {
                    @Override public void onSuccess(RTCSessionDescription answer) {
                        sub.setLocalDescription(answer, new SetSessionDescriptionObserver() {
                            @Override public void onSuccess() { relayAnswerToPublisher(answer); }
                            @Override public void onFailure(String e) { log.error("[MicTest] sub setLocalDescription failed: {}", e); }
                        });
                    }
                    @Override public void onFailure(String e) { log.error("[MicTest] createAnswer failed: {}", e); }
                });
            }
            @Override public void onFailure(String e) { log.error("[MicTest] sub setRemoteDescription failed: {}", e); }
        });
    }

    private void relayAnswerToPublisher(RTCSessionDescription answer) {
        RTCPeerConnection pub = micTestPubPc;
        if (pub == null) return;
        pub.setRemoteDescription(answer, new SetSessionDescriptionObserver() {
            @Override public void onSuccess() {}
            @Override public void onFailure(String e) { log.error("[MicTest] pub setRemoteDescription failed: {}", e); }
        });
    }

    /** Tears down the mic-test loopback. Safe to call even if it was never started. */
    public void stopMicTestLoopback() {
        stopMicTestLoopback(true);
    }

    /** @param endTest the settings test is over (not just a loopback rebuild): voice may idle out. */
    private void stopMicTestLoopback(boolean endTest) {
        if (endTest) {
            micTestActive = false;
            if (currentChannelId == null) scheduleIdleStop();
        }
        if (audioPipeline != null) audioPipeline.setMicTestFeed(false);
        if (micTestRemoteTrack != null && micTestReceiver != null) {
            try { micTestRemoteTrack.removeSink(micTestReceiver); } catch (Throwable ignored) {}
        }
        if (micTestReceiver != null) { micTestReceiver.close(); micTestReceiver = null; }
        micTestRemoteTrack = null;
        if (micTestPubPc != null) { micTestPubPc.close(); micTestPubPc = null; }
        if (micTestSubPc != null) { micTestSubPc.close(); micTestSubPc = null; }
    }

    /** Minimal observer shared by both ends of the local mic-test loopback pair. */
    private class MicTestLoopbackObserver implements PeerConnectionObserver {
        private final boolean isPublisherSide;
        MicTestLoopbackObserver(boolean isPublisherSide) { this.isPublisherSide = isPublisherSide; }

        @Override public void onIceCandidate(RTCIceCandidate candidate) {
            RTCPeerConnection other = isPublisherSide ? micTestSubPc : micTestPubPc;
            if (other != null) other.addIceCandidate(candidate);
        }
        @Override public void onTrack(RTCRtpTransceiver transceiver) {
            if (isPublisherSide) return;
            MediaStreamTrack track = transceiver.getReceiver().getTrack();
            if (!(track instanceof AudioTrack remoteTrack)) return;

            UserVoiceReceiver receiver = new UserVoiceReceiver(1.0f, UserSettings.getInstance().getOutputDevice());
            // Deliberately NOT tapped into the AEC reference: cancelling the very sound the
            // user is trying to hear would defeat the mic test.
            remoteTrack.addSink(receiver, AudioDataAccess.REUSED);
            micTestRemoteTrack = remoteTrack;
            micTestReceiver    = receiver;
            log.info("[MicTest] Loopback track connected");
        }
        @Override public void onConnectionChange(RTCPeerConnectionState s)          {}
        @Override public void onIceCandidateError(RTCPeerConnectionIceErrorEvent e) {
            log.warn("[MicTest] ICE error: {}", e.getErrorText());
        }
        @Override public void onSignalingChange(RTCSignalingState s)        {}
        @Override public void onIceConnectionChange(RTCIceConnectionState s){}
        @Override public void onIceGatheringChange(RTCIceGatheringState s)  {}
        @Override public void onAddStream(MediaStream stream)               {}
        @Override public void onRemoveStream(MediaStream stream)            {}
        @Override public void onDataChannel(RTCDataChannel channel)         {}
        @Override public void onRenegotiationNeeded()                       {}
        @Override public void onRemoveTrack(RTCRtpReceiver receiver)        {}
        @Override public void onAddTrack(RTCRtpReceiver r, MediaStream[] s) {}
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * Restores the saved device names for display and starts forwarding hot-plug events to
     * the device-list listeners. The devices themselves are opened elsewhere (capture by
     * MicCapture, output by the receivers' SourceDataLines); the ADM is headless.
     */
    private synchronized void registerDeviceChangeListener() {
        onDeviceThread(() -> { registerDeviceChangeListenerNow(); return null; });
    }

    /**
     * webrtc-java's device enumeration initialises COM on the first thread that calls it, and
     * fails (RPC_E_CHANGED_MODE) on a thread that is already in another apartment — e.g. a virtual
     * thread's carrier that javax.sound's device listing put in the MTA. The engine used to make
     * that first call at login on its own fresh thread; now that it starts on demand, every
     * MediaDevices call goes through this one dedicated thread instead (created on first use).
     */
    private static final ExecutorService DEVICE_THREAD = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "webrtc-devices");
        t.setDaemon(true);
        return t;
    });

    private static <T> T onDeviceThread(java.util.concurrent.Callable<T> call) {
        try {
            return DEVICE_THREAD.submit(call).get();
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new IllegalStateException(cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for the device thread", e);
        }
    }

    private void registerDeviceChangeListenerNow() {
        String savedOutput = UserSettings.getInstance().getOutputDevice();
        if (savedOutput != null && !savedOutput.equals("Default")
                && MediaDevices.getAudioRenderDevices().stream().anyMatch(d -> d.getName().equals(savedOutput))) {
            currentOutputDeviceName = savedOutput;
        }

        // Restore current input device name for display purposes (actual capture via javax.sound)
        String savedInput = UserSettings.getInstance().getInputDevice();
        if (savedInput != null && !savedInput.equals("Default")) {
            currentInputDeviceName = savedInput;
        }

        if (deviceChangeListener != null) return; // kept across an idle stop
        deviceChangeListener = new DeviceChangeListener() {
            @Override public void deviceConnected(Device device) {
                deviceListListeners.forEach(Runnable::run);
            }
            @Override public void deviceDisconnected(Device device) {
                deviceListListeners.forEach(Runnable::run);
            }
        };
        MediaDevices.addDeviceChangeListener(deviceChangeListener);
    }

    /**
     * No ICE servers. The SFU advertises its own reachable candidates (its node IP on
     * the media ports), and checks from our host candidates reach it — LiveKit learns
     * our NAT-mapped address from those. TURN, if an installation ever configures it,
     * arrives in the JoinResponse. (The STUN entry that used to sit here
     * pointed at LiveKit's TCP signal port, where no STUN server ever answered — and
     * that port is loopback-only on the installation now.)
     */
    private RTCConfiguration buildRTCConfiguration() {
        return new RTCConfiguration();
    }

    private void closePeerConnections() {
        if (publisherPc != null) { publisherPc.close();  publisherPc  = null; }
        if (subscriberPc != null){ subscriberPc.close(); subscriberPc = null; }
    }

    // ── End-to-end encryption ─────────────────────────────────────────────────

    private VoiceIdentity voiceIdentity(UUID serverId, UUID channelId, UUID selfId) {
        UUID installationId = App.getCachedServerPage().getServer().getInstallationId();
        return new DeviceVoiceIdentity(App.getServices().hub().getAuth().deviceKey(),
                installationId, serverId, channelId, selfId,
                userId -> App.getServices().hub().getServerService().getDeviceKeys(serverId, userId),
                userId -> listedName(channelId, userId) != null,
                userId -> {
                    String name = listedName(channelId, userId);
                    Platform.runLater(() -> new CustomNotification("Participant Not Verified",
                            "Could not confirm who " + (name != null ? name : "a participant")
                                    + " is, so you can't hear each other.",
                            new FontIcon(MaterialDesignS.SHIELD_ALERT)).showNotification());
                });
    }

    /** The name the channel list shows for a user in {@code channelId}, null if it doesn't show them. */
    private static String listedName(UUID channelId, UUID userId) {
        CompletableFuture<String> name = new CompletableFuture<>();
        Platform.runLater(() -> {
            var page = App.getCachedServerPage();
            var card = page == null ? null : page.getChannelSection().getChannelBoxes().get(channelId);
            name.complete(card == null ? null : card.listedName(userId));
        });
        try {
            return name.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException e) {
            return null;
        }
    }

    /** True while the current call is end-to-end encrypted. */
    public boolean isE2eeActive() {
        return e2ee != null;
    }

    /**
     * A member left a voice channel (USER_LEFT_CHANNEL). If it was ours, the encryption
     * session drops their keys and rotates our own, so they can't follow the call any more.
     */
    public void onVoiceUserLeft(UUID channelId, UUID userId) {
        VoiceE2ee s = e2ee;
        if (s != null && channelId != null && channelId.equals(s.getChannelId())) s.onPeerLeft(userId);
    }

    private void closeE2ee() {
        VoiceE2ee s = e2ee;
        e2ee = null;
        if (s != null) s.close();
    }

    /**
     * Adds a send-only audio transceiver to the publisher. In an encrypted call its sender
     * gets the encryptor before the first offer (so no frame ever leaves unencrypted), and
     * RED is taken out of its codec list: a RED packet bundles several frames and would not
     * decrypt as one.
     */
    private void addSendTransceiver(AudioTrack track, VoiceE2ee session) {
        RTCRtpTransceiverInit init = new RTCRtpTransceiverInit();
        init.direction = RTCRtpTransceiverDirection.SEND_ONLY;
        RTCRtpTransceiver transceiver = publisherPc.addTransceiver(track, init);
        if (session == null || transceiver == null) return;
        RTCRtpSender sender = transceiver.getSender();
        try {
            sender.setTransform(session.createEncryptor());
            try {
                List<RTCRtpCodecCapability> codecs = new ArrayList<>(
                        factory.getRtpSenderCapabilities(dev.onvoid.webrtc.media.MediaType.AUDIO).getCodecs());
                if (codecs.removeIf(c -> "red".equalsIgnoreCase(c.getName()))) {
                    transceiver.setCodecPreferences(codecs);
                }
            } catch (Throwable t) {
                log.warn("[E2EE] Could not exclude RED from audio codecs: {}", t.toString());
            }
        } finally {
            // The transform stays on the native sender; these wrappers were only needed here.
            try { sender.dispose(); } catch (Throwable ignored) {}
            try { transceiver.dispose(); } catch (Throwable ignored) {}
        }
    }
}
