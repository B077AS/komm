package komm.webrtc.audio;

import komm.platform.OS;
import lombok.extern.slf4j.Slf4j;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * Captures the Windows system render mix <em>excluding our own process tree</em> via
 * WASAPI process-loopback in EXCLUDE mode, and delivers it as 10&nbsp;ms / 480-sample,
 * 48&nbsp;kHz mono 16-bit PCM frames suitable for {@code CustomAudioSource.pushAudio(...)}.
 *
 * <h3>Why process-loopback EXCLUDE</h3>
 * <p>A plain render-endpoint loopback would also capture the audio Komm itself is playing
 * (remote participants' voices + soundboard). Re-publishing that would echo everyone back
 * to the room. The {@code PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE} activation
 * captures the full system mix <em>minus</em> our PID and children, which is exactly the
 * "everything on my screen except Komm" signal we want.</p>
 *
 * <h3>How it works (Win32)</h3>
 * <ol>
 *   <li>{@code ActivateAudioInterfaceAsync("VAD\\Process_Loopback", IID_IAudioClient, params, handler)}
 *       where {@code params} is a {@code PROPVARIANT(VT_BLOB)} wrapping
 *       {@code AUDIOCLIENT_ACTIVATION_PARAMS{ PROCESS_LOOPBACK, ourPid, EXCLUDE }}.</li>
 *   <li>Activation is asynchronous; we supply a hand-rolled COM
 *       {@code IActivateAudioInterfaceCompletionHandler} whose {@code ActivateCompleted}
 *       just signals a latch. We then call {@code GetActivateResult} for the {@code IAudioClient}.</li>
 *   <li>{@code IAudioClient::Initialize(SHARED, LOOPBACK|EVENTCALLBACK, …)} — process loopback
 *       <b>requires</b> event-driven mode — then {@code SetEventHandle}, {@code GetService(IAudioCaptureClient)},
 *       {@code Start}, and an event-driven {@code GetBuffer}/{@code ReleaseBuffer} loop.</li>
 * </ol>
 *
 * <h3>FFM, not JNA</h3>
 * <p>All Win32 and COM calls go through the Foreign Function &amp; Memory API. COM methods are
 * called through their vtable slots with downcall handles created once per signature, the
 * capture loop's out-parameters are allocated once, and samples are read straight out of the
 * WASAPI buffer — the steady state (100 packets a second for as long as a share streams audio)
 * allocates nothing. The JNA version dispatched every call reflectively ({@code Function.invokeInt}
 * with a fresh {@code Object[]}), allocated new by-reference holders per packet, copied each
 * buffer into a {@code byte[]} and allocated a new output array per 10 ms frame.</p>
 *
 * <p>The instance is single-use: {@link #start} once, then {@link #stop}. The {@code byte[]}
 * handed to the frame callback is reused for the next frame: consumers must copy what they keep
 * ({@code CustomAudioSource.pushAudio} does).</p>
 *
 * <p>Requires Windows 10 build 19041+ (process loopback API). {@link #isSupported()} gates the
 * UI; any runtime activation/init failure throws from {@link #start} so the caller can disable
 * the feature with a notice instead of producing broken or echoing audio.</p>
 */
@Slf4j
public class SystemAudioLoopbackCapture implements AudioLoopbackCapture {

    // ── Output frame geometry (matches CustomAudioSource.pushAudio contract used elsewhere) ──
    private static final int OUT_SAMPLE_RATE = 48_000;
    private static final int OUT_FRAME_SAMPLES = 480;          // 10 ms @ 48 kHz, mono
    private static final int OUT_FRAME_BYTES = OUT_FRAME_SAMPLES * 2;

    // ── Win32 / WASAPI constants ─────────────────────────────────────────────
    private static final String VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK = "VAD\\Process_Loopback";

    private static final int S_OK = 0;
    private static final int E_NOINTERFACE = 0x80004002;
    private static final int AUDCLNT_E_UNSUPPORTED_FORMAT = 0x88890008;

    private static final int AUDCLNT_SHAREMODE_SHARED = 0;
    private static final int AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000;
    private static final int AUDCLNT_STREAMFLAGS_EVENTCALLBACK = 0x00040000;
    private static final int AUDCLNT_BUFFERFLAGS_SILENT = 0x2;

    private static final int VT_BLOB = 65;

    // AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK = 1
    private static final int ACTIVATION_TYPE_PROCESS_LOOPBACK = 1;
    // PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE = 1
    private static final int PROCESS_LOOPBACK_MODE_EXCLUDE = 1;

    private static final int COINIT_MULTITHREADED = 0x0;
    private static final int WAIT_OBJECT_0 = 0x0;

    // WAVEFORMATEX format tags
    private static final int WAVE_FORMAT_PCM = 1;
    private static final int WAVE_FORMAT_IEEE_FLOAT = 3;

    // ── vtable indices ───────────────────────────────────────────────────────
    // IAudioClient : IUnknown(0,1,2)
    private static final int IAUDIOCLIENT_INITIALIZE = 3;
    private static final int IAUDIOCLIENT_START = 10;
    private static final int IAUDIOCLIENT_STOP = 11;
    private static final int IAUDIOCLIENT_SETEVENTHANDLE = 13;
    private static final int IAUDIOCLIENT_GETSERVICE = 14;
    // IAudioCaptureClient : IUnknown(0,1,2)
    private static final int ICAPTURECLIENT_GETBUFFER = 3;
    private static final int ICAPTURECLIENT_RELEASEBUFFER = 4;
    private static final int ICAPTURECLIENT_GETNEXTPACKETSIZE = 5;
    // IActivateAudioInterfaceAsyncOperation : IUnknown(0,1,2)
    private static final int IASYNCOP_GETACTIVATERESULT = 3;
    // IUnknown
    private static final int IUNKNOWN_RELEASE = 2;

    // ── GUIDs ────────────────────────────────────────────────────────────────
    private static final String IID_IAUDIOCLIENT        = "1CB9AD4C-DBFA-4C32-B178-C2F568A703B2";
    private static final String IID_IAUDIOCAPTURECLIENT = "C8ADBD64-E71E-48A0-A4DE-185C395CD317";
    private static final String IID_IUNKNOWN            = "00000000-0000-0000-C000-000000000046";
    private static final String IID_COMPLETION          = "41D949AB-9862-444A-80F6-C261334DA5EB";
    // IAgileObject — a marker interface (no methods). ActivateAudioInterfaceAsync requires the
    // completion handler to be agile; we satisfy that by handing back our own IUnknown vtable.
    private static final String IID_IAGILEOBJECT        = "94EA2B94-E9CC-49E0-C0FF-EE64CA8F5B90";

    // ── Native bindings (FFM) ────────────────────────────────────────────────
    private static final Linker LINKER = Linker.nativeLinker();

    /** Win32 entry points, bound on first use (this class is only touched on Windows). */
    private static final class Win32 {
        static final MethodHandle CO_INITIALIZE_EX, CO_UNINITIALIZE, CREATE_EVENT_W, SET_EVENT,
                WAIT_FOR_SINGLE_OBJECT, CLOSE_HANDLE, ACTIVATE_AUDIO_INTERFACE_ASYNC;
        static {
            SymbolLookup ole32 = SymbolLookup.libraryLookup("ole32", Arena.global());
            SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
            SymbolLookup mmdevapi = SymbolLookup.libraryLookup("Mmdevapi", Arena.global());
            CO_INITIALIZE_EX = down(ole32, "CoInitializeEx", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
            CO_UNINITIALIZE = down(ole32, "CoUninitialize", FunctionDescriptor.ofVoid());
            CREATE_EVENT_W = down(kernel32, "CreateEventW",
                    FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS));
            SET_EVENT = down(kernel32, "SetEvent", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            WAIT_FOR_SINGLE_OBJECT = down(kernel32, "WaitForSingleObject",
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
            CLOSE_HANDLE = down(kernel32, "CloseHandle", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            ACTIVATE_AUDIO_INTERFACE_ASYNC = down(mmdevapi, "ActivateAudioInterfaceAsync",
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        }
        private static MethodHandle down(SymbolLookup lib, String name, FunctionDescriptor fd) {
            return LINKER.downcallHandle(lib.find(name).orElseThrow(
                    () -> new UnsatisfiedLinkError("missing " + name)), fd);
        }
    }

    /**
     * COM method signatures. Each handle takes the method's address (read from the object's
     * vtable) as its first argument, then {@code this}, then the method's own parameters.
     */
    private static final class Com {
        /** HRESULT/ULONG m(this) — Release, Start, Stop. */
        static final MethodHandle NO_ARGS = LINKER.downcallHandle(FunctionDescriptor.of(JAVA_INT, ADDRESS));
        /** HRESULT m(this, ptr) — SetEventHandle, GetNextPacketSize. */
        static final MethodHandle PTR = LINKER.downcallHandle(FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        /** HRESULT m(this, ptr, ptr) — GetActivateResult, GetService. */
        static final MethodHandle PTR_PTR = LINKER.downcallHandle(FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        /** HRESULT ReleaseBuffer(this, UINT32). */
        static final MethodHandle INT = LINKER.downcallHandle(FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        /** HRESULT GetBuffer(this, BYTE**, UINT32*, DWORD*, UINT64*, UINT64*). */
        static final MethodHandle GET_BUFFER = LINKER.downcallHandle(
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        /** HRESULT Initialize(this, AUDCLNT_SHAREMODE, DWORD, REFERENCE_TIME, REFERENCE_TIME, WAVEFORMATEX*, LPCGUID). */
        static final MethodHandle INITIALIZE = LINKER.downcallHandle(
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG, ADDRESS, ADDRESS));
    }

    // ── State ────────────────────────────────────────────────────────────────
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread thread;
    private Consumer<byte[]> frameCallback;

    /**
     * Holds the completion handler's vtable and upcall stubs. Freed only when this (single-use)
     * object becomes unreachable, because COM may still Release the handler after activation.
     */
    private final Arena handlerArena = Arena.ofAuto();
    private MemorySegment handlerObject;
    private final AtomicInteger handlerRefCount = new AtomicInteger(1);

    private final CountDownLatch activationLatch = new CountDownLatch(1);
    private volatile MemorySegment asyncOperation;   // IActivateAudioInterfaceAsyncOperation*

    // Capture-thread-owned native handles
    private MemorySegment audioClient = MemorySegment.NULL;
    private MemorySegment captureClient = MemorySegment.NULL;
    private volatile MemorySegment eventHandle = MemorySegment.NULL;

    // Output mono accumulator and the (reused) frame handed to the callback
    private final short[] monoAccum = new short[OUT_FRAME_SAMPLES];
    private final byte[] outFrame = new byte[OUT_FRAME_BYTES];
    private int monoCount = 0;

    // ── Capability gate ──────────────────────────────────────────────────────

    /** True only on Windows 10 build 19041+ where the process-loopback API exists. */
    public static boolean isSupported() {
        if (!OS.isWindows()) return false;
        try {
            return OS.windowsBuild() >= 19041;
        } catch (Throwable t) {
            log.debug("[ScreenAudio] Could not read Windows build number: {}", t.getMessage());
            return false;
        }
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────

    /**
     * Starts capture on a dedicated MTA daemon thread. Blocks until the WASAPI client
     * is activated and started (or throws if activation/initialization fails).
     *
     * @param frameCallback receives one {@code byte[960]} (480 mono 16-bit LE samples) per 10 ms;
     *                      the array is reused for the next frame
     */
    @Override
    public synchronized void start(Consumer<byte[]> frameCallback) {
        if (running.getAndSet(true)) return;
        this.frameCallback = frameCallback;

        CountDownLatch startupGate = new CountDownLatch(1);
        Throwable[] startupError = new Throwable[1];

        thread = new Thread(() -> {
            boolean comInit = false;
            try (Arena arena = Arena.ofConfined()) {
                int hr = (int) Win32.CO_INITIALIZE_EX.invokeExact(MemorySegment.NULL, COINIT_MULTITHREADED);
                // S_OK or S_FALSE (already initialized) are both fine.
                comInit = (hr >= 0);

                activate(arena);           // → audioClient
                initializeClient(arena);   // Initialize + SetEventHandle + GetService + Start

                startupGate.countDown();
                captureLoop(arena);
            } catch (Throwable t) {
                startupError[0] = t;
                startupGate.countDown();
            } finally {
                cleanupNative();
                if (comInit) {
                    try { Win32.CO_UNINITIALIZE.invokeExact(); } catch (Throwable ignored) {}
                }
            }
        }, "screen-audio-capture");
        thread.setDaemon(true);
        thread.setPriority(Thread.MAX_PRIORITY - 1);
        thread.start();

        try {
            startupGate.await(8, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        if (startupError[0] != null) {
            running.set(false);
            throw new IllegalStateException(
                    "System audio capture failed to start: " + startupError[0].getMessage(),
                    startupError[0]);
        }
        log.info("[ScreenAudio] Capture started (process-loopback EXCLUDE, pid={})",
                ProcessHandle.current().pid());
    }

    @Override
    public synchronized void stop() {
        if (!running.getAndSet(false)) return;
        if (thread != null) {
            // Nudge the event so the loop wakes promptly instead of waiting out its timeout.
            MemorySegment ev = eventHandle;
            if (!ev.equals(MemorySegment.NULL)) {
                try { int ignored = (int) Win32.SET_EVENT.invokeExact(ev); } catch (Throwable ignored) {}
            }
            try { thread.join(1500); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        log.info("[ScreenAudio] Capture stopped");
    }

    @Override
    public boolean isRunning() { return running.get(); }

    // ── Activation (async COM) ───────────────────────────────────────────────

    private void activate(Arena arena) throws Throwable {
        buildCompletionHandler();

        // AUDIOCLIENT_ACTIVATION_PARAMS { int ActivationType; { DWORD pid; int mode; } }  (12 bytes)
        MemorySegment params = arena.allocate(12, 8);
        params.set(JAVA_INT, 0, ACTIVATION_TYPE_PROCESS_LOOPBACK);
        params.set(JAVA_INT, 4, (int) ProcessHandle.current().pid());
        params.set(JAVA_INT, 8, PROCESS_LOOPBACK_MODE_EXCLUDE);

        // PROPVARIANT { VARTYPE vt; … ; BLOB { ULONG cbSize; void* pBlobData; } }  (24 bytes, x64)
        MemorySegment propvariant = arena.allocate(24, 8);
        propvariant.set(JAVA_SHORT, 0, (short) VT_BLOB);
        propvariant.set(JAVA_INT, 8, (int) params.byteSize());   // BLOB.cbSize
        propvariant.set(ADDRESS, 16, params);                     // BLOB.pBlobData

        MemorySegment op = arena.allocate(ADDRESS);
        int hr = (int) Win32.ACTIVATE_AUDIO_INTERFACE_ASYNC.invokeExact(
                wideString(arena, VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK),
                guid(arena, IID_IAUDIOCLIENT), propvariant, handlerObject, op);
        if (hr != S_OK) {
            throw new IllegalStateException("ActivateAudioInterfaceAsync failed: " + hrHex(hr));
        }

        if (!activationLatch.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Activation completion handler timed out");
        }

        MemorySegment asyncOp = asyncOperation != null ? asyncOperation : op.get(ADDRESS, 0);
        if (asyncOp.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("No async operation returned from activation");
        }

        // IActivateAudioInterfaceAsyncOperation::GetActivateResult(HRESULT*, IUnknown**)
        MemorySegment activateResult = arena.allocate(JAVA_INT);
        MemorySegment activatedInterface = arena.allocate(ADDRESS);
        int ghr = (int) Com.PTR_PTR.invokeExact(vfn(asyncOp, IASYNCOP_GETACTIVATERESULT), asyncOp,
                activateResult, activatedInterface);
        // Done with the async operation regardless of outcome.
        try { int ignored = (int) Com.NO_ARGS.invokeExact(vfn(asyncOp, IUNKNOWN_RELEASE), asyncOp); } catch (Throwable ignored) {}
        asyncOperation = null;

        if (ghr != S_OK) {
            throw new IllegalStateException("GetActivateResult failed: " + hrHex(ghr));
        }
        if (activateResult.get(JAVA_INT, 0) != S_OK) {
            throw new IllegalStateException("Activation result error: " + hrHex(activateResult.get(JAVA_INT, 0)));
        }
        audioClient = activatedInterface.get(ADDRESS, 0);
        if (audioClient.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("Activation returned a null IAudioClient");
        }
    }

    /** IActivateAudioInterfaceCompletionHandler: a one-slot object pointing at a 4-entry vtable of upcalls. */
    private void buildCompletionHandler() throws ReflectiveOperationException {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodType threeAddr = MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class);
        MethodType oneAddr = MethodType.methodType(int.class, MemorySegment.class);
        MethodType twoAddr = MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class);

        MemorySegment qi = LINKER.upcallStub(
                lookup.findVirtual(SystemAudioLoopbackCapture.class, "handlerQueryInterface", threeAddr).bindTo(this),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS), handlerArena);
        MemorySegment addRef = LINKER.upcallStub(
                lookup.findVirtual(SystemAudioLoopbackCapture.class, "handlerAddRef", oneAddr).bindTo(this),
                FunctionDescriptor.of(JAVA_INT, ADDRESS), handlerArena);
        MemorySegment release = LINKER.upcallStub(
                lookup.findVirtual(SystemAudioLoopbackCapture.class, "handlerRelease", oneAddr).bindTo(this),
                FunctionDescriptor.of(JAVA_INT, ADDRESS), handlerArena);
        MemorySegment completed = LINKER.upcallStub(
                lookup.findVirtual(SystemAudioLoopbackCapture.class, "handlerActivateCompleted", twoAddr).bindTo(this),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), handlerArena);

        MemorySegment vtable = handlerArena.allocate(ADDRESS, 4);
        vtable.setAtIndex(ADDRESS, 0, qi);
        vtable.setAtIndex(ADDRESS, 1, addRef);
        vtable.setAtIndex(ADDRESS, 2, release);
        vtable.setAtIndex(ADDRESS, 3, completed);

        handlerObject = handlerArena.allocate(ADDRESS);
        handlerObject.set(ADDRESS, 0, vtable);
    }

    // Upcall targets (called by COM on its own threads; must never throw).
    private int handlerQueryInterface(MemorySegment thisPtr, MemorySegment riid, MemorySegment ppvObject) {
        MemorySegment ppv = ppvObject.reinterpret(ADDRESS.byteSize());
        String iid = guidString(riid);
        if (IID_IUNKNOWN.equals(iid) || IID_COMPLETION.equals(iid) || IID_IAGILEOBJECT.equals(iid)) {
            ppv.set(ADDRESS, 0, thisPtr);
            handlerRefCount.incrementAndGet();
            return S_OK;
        }
        ppv.set(ADDRESS, 0, MemorySegment.NULL);
        return E_NOINTERFACE;
    }

    private int handlerAddRef(MemorySegment thisPtr) {
        return handlerRefCount.incrementAndGet();
    }

    private int handlerRelease(MemorySegment thisPtr) {
        return handlerRefCount.decrementAndGet();
    }

    private int handlerActivateCompleted(MemorySegment thisPtr, MemorySegment activateOperation) {
        this.asyncOperation = activateOperation;
        activationLatch.countDown();
        return S_OK;
    }

    // ── Client initialization ────────────────────────────────────────────────

    private boolean captureFloat = false;   // true if we negotiated 32-bit float instead of PCM16
    private int captureChannels = 2;

    private void initializeClient(Arena arena) throws Throwable {
        // Try 48 kHz stereo 16-bit PCM first; fall back to 32-bit float if rejected.
        int hr = tryInitialize(arena, WAVE_FORMAT_PCM, 16);
        if (hr == AUDCLNT_E_UNSUPPORTED_FORMAT) {
            log.info("[ScreenAudio] PCM16 rejected, retrying with 32-bit float");
            captureFloat = true;
            hr = tryInitialize(arena, WAVE_FORMAT_IEEE_FLOAT, 32);
        }
        if (hr != S_OK) {
            throw new IllegalStateException("IAudioClient::Initialize failed: " + hrHex(hr));
        }

        MemorySegment ev = (MemorySegment) Win32.CREATE_EVENT_W.invokeExact(
                MemorySegment.NULL, 0, 0, MemorySegment.NULL);
        if (ev.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("CreateEvent failed");
        }
        eventHandle = ev;
        int shr = (int) Com.PTR.invokeExact(vfn(audioClient, IAUDIOCLIENT_SETEVENTHANDLE), audioClient, ev);
        if (shr != S_OK) throw new IllegalStateException("SetEventHandle failed: " + hrHex(shr));

        MemorySegment svc = arena.allocate(ADDRESS);
        int chr = (int) Com.PTR_PTR.invokeExact(vfn(audioClient, IAUDIOCLIENT_GETSERVICE), audioClient,
                guid(arena, IID_IAUDIOCAPTURECLIENT), svc);
        if (chr != S_OK) throw new IllegalStateException("GetService(IAudioCaptureClient) failed: " + hrHex(chr));
        captureClient = svc.get(ADDRESS, 0);

        int strt = (int) Com.NO_ARGS.invokeExact(vfn(audioClient, IAUDIOCLIENT_START), audioClient);
        if (strt != S_OK) throw new IllegalStateException("IAudioClient::Start failed: " + hrHex(strt));
    }

    private int tryInitialize(Arena arena, int formatTag, int bits) throws Throwable {
        captureChannels = 2;
        int blockAlign = captureChannels * bits / 8;

        // WAVEFORMATEX (18 bytes)
        MemorySegment fmt = arena.allocate(18, 4);
        fmt.set(JAVA_SHORT, 0, (short) formatTag);                        // wFormatTag
        fmt.set(JAVA_SHORT, 2, (short) captureChannels);                  // nChannels
        fmt.set(JAVA_INT, 4, OUT_SAMPLE_RATE);                            // nSamplesPerSec
        fmt.set(JAVA_INT, 8, OUT_SAMPLE_RATE * blockAlign);               // nAvgBytesPerSec
        fmt.set(JAVA_SHORT, 12, (short) blockAlign);                      // nBlockAlign
        fmt.set(JAVA_SHORT, 14, (short) bits);                            // wBitsPerSample
        fmt.set(JAVA_SHORT, 16, (short) 0);                               // cbSize

        int flags = AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK;
        // Shared, event-driven: pass 0 for both buffer duration and periodicity.
        return (int) Com.INITIALIZE.invokeExact(vfn(audioClient, IAUDIOCLIENT_INITIALIZE), audioClient,
                AUDCLNT_SHAREMODE_SHARED, flags, 0L, 0L, fmt, MemorySegment.NULL);
    }

    // ── Capture loop ─────────────────────────────────────────────────────────

    private void captureLoop(Arena arena) throws Throwable {
        // Out-parameters and method addresses, resolved once.
        final MemorySegment packet = arena.allocate(JAVA_INT);
        final MemorySegment ppData = arena.allocate(ADDRESS);
        final MemorySegment numFrames = arena.allocate(JAVA_INT);
        final MemorySegment dwFlags = arena.allocate(JAVA_INT);
        final MemorySegment client = captureClient;
        final MemorySegment getNextPacketSize = vfn(client, ICAPTURECLIENT_GETNEXTPACKETSIZE);
        final MemorySegment getBuffer = vfn(client, ICAPTURECLIENT_GETBUFFER);
        final MemorySegment releaseBuffer = vfn(client, ICAPTURECLIENT_RELEASEBUFFER);
        final MemorySegment event = eventHandle;
        final int blockAlign = captureChannels * (captureFloat ? 4 : 2);

        while (running.get()) {
            int wr = (int) Win32.WAIT_FOR_SINGLE_OBJECT.invokeExact(event, 2000);
            if (wr != WAIT_OBJECT_0) continue;        // timeout — re-check running flag
            if (!running.get()) break;

            if ((int) Com.PTR.invokeExact(getNextPacketSize, client, packet) != S_OK) continue;

            while (packet.get(JAVA_INT, 0) > 0 && running.get()) {
                int hr = (int) Com.GET_BUFFER.invokeExact(getBuffer, client,
                        ppData, numFrames, dwFlags, MemorySegment.NULL, MemorySegment.NULL);
                if (hr != S_OK) break;

                int frames = numFrames.get(JAVA_INT, 0);
                boolean silent = (dwFlags.get(JAVA_INT, 0) & AUDCLNT_BUFFERFLAGS_SILENT) != 0;
                MemorySegment data = ppData.get(ADDRESS, 0);

                if (frames > 0) {
                    if (silent || data.equals(MemorySegment.NULL)) emitSilence(frames);
                    else processBuffer(data.reinterpret((long) frames * blockAlign), frames, blockAlign);
                }

                int ignored = (int) Com.INT.invokeExact(releaseBuffer, client, frames);
                if ((int) Com.PTR.invokeExact(getNextPacketSize, client, packet) != S_OK) break;
            }
        }
    }

    /** Downmix interleaved stereo (PCM16 or float32) to mono and emit in 480-sample frames. */
    private void processBuffer(MemorySegment data, int frames, int blockAlign) {
        for (int i = 0; i < frames; i++) {
            long base = (long) i * blockAlign;
            int mono;
            if (captureFloat) {
                float l = data.get(ValueLayout.JAVA_FLOAT_UNALIGNED, base);
                float r = captureChannels > 1 ? data.get(ValueLayout.JAVA_FLOAT_UNALIGNED, base + 4) : l;
                mono = clamp16(Math.round((l + r) * 0.5f * 32767f));
            } else {
                int l = data.get(ValueLayout.JAVA_SHORT_UNALIGNED, base);
                int r = captureChannels > 1 ? data.get(ValueLayout.JAVA_SHORT_UNALIGNED, base + 2) : l;
                mono = clamp16((l + r) >> 1);
            }
            pushMono((short) mono);
        }
    }

    private void emitSilence(int frames) {
        for (int i = 0; i < frames; i++) pushMono((short) 0);
    }

    private void pushMono(short sample) {
        monoAccum[monoCount++] = sample;
        if (monoCount == OUT_FRAME_SAMPLES) {
            byte[] out = outFrame;
            for (int i = 0; i < OUT_FRAME_SAMPLES; i++) {
                out[i * 2] = (byte) monoAccum[i];
                out[i * 2 + 1] = (byte) (monoAccum[i] >> 8);
            }
            monoCount = 0;
            Consumer<byte[]> cb = frameCallback;
            if (cb != null) {
                try { cb.accept(out); } catch (Throwable t) {
                    log.debug("[ScreenAudio] frame callback error: {}", t.getMessage());
                }
            }
        }
    }

    // ── Cleanup ──────────────────────────────────────────────────────────────

    private void cleanupNative() {
        if (!audioClient.equals(MemorySegment.NULL)) {
            try { int ignored = (int) Com.NO_ARGS.invokeExact(vfn(audioClient, IAUDIOCLIENT_STOP), audioClient); } catch (Throwable ignored) {}
        }
        if (!captureClient.equals(MemorySegment.NULL)) {
            try { int ignored = (int) Com.NO_ARGS.invokeExact(vfn(captureClient, IUNKNOWN_RELEASE), captureClient); } catch (Throwable ignored) {}
            captureClient = MemorySegment.NULL;
        }
        if (!audioClient.equals(MemorySegment.NULL)) {
            try { int ignored = (int) Com.NO_ARGS.invokeExact(vfn(audioClient, IUNKNOWN_RELEASE), audioClient); } catch (Throwable ignored) {}
            audioClient = MemorySegment.NULL;
        }
        MemorySegment ev = eventHandle;
        if (!ev.equals(MemorySegment.NULL)) {
            eventHandle = MemorySegment.NULL;
            try { int ignored = (int) Win32.CLOSE_HANDLE.invokeExact(ev); } catch (Throwable ignored) {}
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** Address of vtable slot {@code index} of COM object {@code iface}. */
    private static MemorySegment vfn(MemorySegment iface, int index) {
        MemorySegment vtbl = iface.reinterpret(ADDRESS.byteSize()).get(ADDRESS, 0);
        return vtbl.reinterpret((index + 1) * ADDRESS.byteSize()).getAtIndex(ADDRESS, index);
    }

    /** A Win32 GUID (Data1 LE, Data2 LE, Data3 LE, Data4 bytes) for the given "XXXXXXXX-XXXX-…" string. */
    private static MemorySegment guid(Arena arena, String s) {
        UUID u = UUID.fromString(s);
        long msb = u.getMostSignificantBits(), lsb = u.getLeastSignificantBits();
        MemorySegment g = arena.allocate(16, 4);
        g.set(JAVA_INT, 0, (int) (msb >>> 32));
        g.set(JAVA_SHORT, 4, (short) (msb >>> 16));
        g.set(JAVA_SHORT, 6, (short) msb);
        for (int i = 0; i < 8; i++) g.set(ValueLayout.JAVA_BYTE, 8 + i, (byte) (lsb >>> (56 - 8 * i)));
        return g;
    }

    /** Reads a native GUID back as an upper-case "XXXXXXXX-XXXX-…" string (same form as the IID constants). */
    private static String guidString(MemorySegment riid) {
        MemorySegment g = riid.reinterpret(16);
        long msb = ((long) g.get(JAVA_INT, 0) << 32)
                | ((g.get(JAVA_SHORT, 4) & 0xFFFFL) << 16)
                | (g.get(JAVA_SHORT, 6) & 0xFFFFL);
        long lsb = 0;
        for (int i = 0; i < 8; i++) lsb = (lsb << 8) | (g.get(ValueLayout.JAVA_BYTE, 8 + i) & 0xFFL);
        return new UUID(msb, lsb).toString().toUpperCase();
    }

    private static MemorySegment wideString(Arena arena, String s) {
        return arena.allocateFrom(s, java.nio.charset.StandardCharsets.UTF_16LE);
    }

    private static int clamp16(int v) {
        if (v > 32767) return 32767;
        if (v < -32768) return -32768;
        return v;
    }

    private static String hrHex(int hr) {
        return "0x" + Integer.toHexString(hr);
    }
}
