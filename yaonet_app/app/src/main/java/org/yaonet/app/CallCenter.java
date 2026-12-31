package org.yaonet.app;

import android.content.Context;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;

import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.Camera2Enumerator;
import org.webrtc.CameraEnumerator;
import org.webrtc.CameraVideoCapturer;
import org.webrtc.DataChannel;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.SurfaceViewRenderer;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;
import org.yaonet.core.Crypto;
import org.yaonet.core.Http;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.Session;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 1:1 语音 / 视频通话：libwebrtc 点对点，信令走 IM 后端 /api/call/signal，ICE 走 /api/ice。
 *
 * 整套分层跟网页端一模一样（worker 里那套 STUN 先行、打洞失败再要 TURN、restartIce）：
 *   - 默认只要 STUN，不花 TURN 的钱；
 *   - 连接变 failed / 断超过 4 秒 → 带 relay=1 再取一次 ICE，setConfiguration + restartIce；
 *   - 中继 20 秒还没通就收尾，不让人对着黑屏等。
 *
 * 这个类是进程级单例：界面（CallActivity）只是绑在它上面的一块画布，
 * 转屏、被别的界面盖住、退到后台再回来都不影响通话本身。
 */
public final class CallCenter {

    public static final String IDLE = "idle", OUT = "out", IN = "in", CONN = "conn", LIVE = "live";

    public interface Listener {
        /** 状态 / 文案变了，界面重画。 */
        void onCall();

        /** 远端视频轨就绪（可能为 null，表示对方没开摄像头）。 */
        void onRemoteVideo(VideoTrack track);
    }

    private static CallCenter inst;

    public static CallCenter get(Context c) {
        synchronized (CallCenter.class) {
            if (inst == null) inst = new CallCenter(c.getApplicationContext());
            return inst;
        }
    }

    public static CallCenter peek() {
        return inst;
    }

    private static final String[] STUN_FALLBACK = {
            "stun:stun.cloudflare.com:3478",
            "stun:stun.l.google.com:19302",
            "stun:stun1.l.google.com:19302",
            "stun:stun2.l.google.com:19302",
            "stun:stun3.l.google.com:19302",
            "stun:stun4.l.google.com:19302",
            "stun:global.stun.twilio.com:3478",
    };

    private final Context app;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Listener listener;

    // ---- 引擎（常驻，通话结束不销毁，下次复用）----
    private PeerConnectionFactory factory;
    private EglBase eglBase;
    private JavaAudioDeviceModule adm;

    // ---- 当前这一通 ----
    private String st = IDLE;
    private String callId;
    private String peerId;
    private String peerName = "通话";
    private String media = "audio";
    private boolean polite;
    private boolean muted;
    private boolean camOff;
    private boolean swapped;
    private boolean redealt;
    private boolean videoEnded;
    private long startedAt;
    private String sub = "";
    private String tip = "";
    private String hangReason = "";

    private PeerConnection pc;
    private AudioSource audioSource;
    private AudioTrack localAudio;
    private VideoSource videoSource;
    private VideoTrack localVideo;
    private VideoTrack remoteVideo;
    private VideoCapturer capturer;
    private SurfaceTextureHelper capHelper;

    private SessionDescription pendingOffer;
    private final List<IceCandidate> pendingCand = new ArrayList<>();
    private boolean remoteSet;

    private SurfaceViewRenderer remoteView;
    private SurfaceViewRenderer localView;

    private Runnable ringTimer;
    private Runnable failTimer;
    private Runnable tick;

    private Session session;
    private ImApi api;

    private CallCenter(Context c) {
        this.app = c;
    }

    // ================= 查询 =================

    public String state() {
        return st;
    }

    public boolean busy() {
        return !IDLE.equals(st);
    }

    public String media() {
        return media;
    }

    public String peerName() {
        return peerName;
    }

    public String callId() {
        return callId;
    }

    public boolean muted() {
        return muted;
    }

    public boolean camOff() {
        return camOff;
    }

    public boolean swapped() {
        return swapped;
    }

    public String sub() {
        return sub;
    }

    public String tip() {
        return tip;
    }

    public long startedAt() {
        return startedAt;
    }

    /** 挂断后要提示的原因（界面取走一次就清掉）。 */
    public String takeHangReason() {
        String r = hangReason;
        hangReason = "";
        return r;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    private void ping() {
        final Listener l = listener;
        if (l == null) return;
        ui.post(new Runnable() {
            @Override
            public void run() {
                l.onCall();
            }
        });
    }

    private void setSub(String s) {
        sub = s;
        ping();
    }

    private void setTip(String s) {
        tip = s;
        ping();
    }

    // ================= 引擎 =================

    private void ensureEngine() {
        // eglBase 只做 GL 上下文，不碰麦克风，留着复用；factory/adm 每次通话结束都会被释放
        if (eglBase == null) eglBase = EglBase.create();
        if (factory != null) return;
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions());
        if (adm == null) adm = JavaAudioDeviceModule.builder(app).createAudioDeviceModule();
        factory = PeerConnectionFactory.builder()
                .setOptions(new PeerConnectionFactory.Options())
                .setAudioDeviceModule(adm)
                .setVideoEncoderFactory(new org.webrtc.DefaultVideoEncoderFactory(eglBase.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new org.webrtc.DefaultVideoDecoderFactory(eglBase.getEglBaseContext()))
                .createPeerConnectionFactory();
    }

    /** 渲染器 init 需要它；顺带保证引擎已就绪。 */
    public EglBase.Context eglContext() {
        try {
            ensureEngine();
            return eglBase == null ? null : eglBase.getEglBaseContext();
        } catch (Exception e) {
            return null;
        }
    }

    private synchronized ImApi ensureApi() throws Exception {
        if (api != null) return api;
        Session s = Session.load();
        if (s == null) throw new IllegalStateException("未登录");
        Crypto.Identity id = Crypto.loadOrCreateIdentity();
        api = new ImApi(s.accessToken, id);
        session = s;
        return api;
    }

    // ================= 拨号 =================

    public void placeCall(String toId, String toName, String kind) {
        if (busy()) return;
        session = Session.load();
        callId = "c" + Long.toString(System.currentTimeMillis(), 36) + Integer.toString((int) (Math.random() * 1e6));
        peerId = toId;
        peerName = toName == null || toName.isEmpty() ? "通话" : toName;
        media = "video".equals(kind) ? "video" : "audio";
        polite = session != null && session.userId != null && session.userId.compareTo(toId) > 0;
        st = OUT;
        redealt = false;
        swapped = false;
        muted = false;
        camOff = false;
        videoEnded = false;
        startedAt = 0;
        sub = "video".equals(media) ? "正在呼叫（视频）…" : "正在呼叫…";
        tip = "正在准备麦克风…";
        ping();

        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    ensureEngine();
                    List<PeerConnection.IceServer> ice = fetchIce(false);
                    startMedia("video".equals(media));
                    final List<PeerConnection.IceServer> fice = ice;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!OUT.equals(st)) return;
                            buildPc(fice);
                            createOffer();
                        }
                    });
                } catch (Exception e) {
                    err = e.getMessage();
                }
                if (err != null) {
                    final String m = err;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            setTip(m);
                            send("cancel", null);
                            scheduleTeardown("", 1800);
                        }
                    });
                }
            }
        });

        ringTimer = new Runnable() {
            @Override
            public void run() {
                if (OUT.equals(st)) {
                    send("cancel", null);
                    teardown("对方没有接听");
                }
            }
        };
        ui.postDelayed(ringTimer, 45000);
    }

    // ================= 接听 =================

    public void accept() {
        if (!IN.equals(st)) return;
        cancel(ringTimer);
        st = CONN;
        setSub("正在接通…");
        setTip("正在准备麦克风…");
        final boolean video = "video".equals(media);
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    ensureEngine();
                    List<PeerConnection.IceServer> ice = fetchIce(false);
                    startMedia(video);
                    final List<PeerConnection.IceServer> fice = ice;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!CONN.equals(st)) return;
                            buildPc(fice);
                            setTip("");
                            answerWithOffer();
                        }
                    });
                } catch (Exception e) {
                    err = e.getMessage();
                }
                if (err != null) {
                    final String m = err;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            send("reject", null);
                            teardown("接听失败：" + m);
                        }
                    });
                }
            }
        });
    }

    public void hangup() {
        if (!busy()) {
            // 状态说已经空闲，但媒体对象还在（外部信令丢了、被系统打断等），照样拆干净
            forceRelease();
            return;
        }
        if (IN.equals(st)) {
            send("reject", null);
        } else if (OUT.equals(st)) {
            send("cancel", null);
        } else {
            send("end", null);
        }
        teardown("");
    }

    public void toggleMute() {
        muted = !muted;
        if (localAudio != null) localAudio.setEnabled(!muted);
        ping();
    }

    public void toggleCam() {
        if (!"video".equals(media)) return;
        camOff = !camOff;
        if (localVideo != null) localVideo.setEnabled(!camOff);
        ping();
    }

    public void toggleSwap() {
        if (!"video".equals(media) || IDLE.equals(st)) return;
        swapped = !swapped;
        applySwap();
        ping();
    }

    // ================= 渲染器 =================

    public void bindRenderers(SurfaceViewRenderer remote, SurfaceViewRenderer local) {
        this.remoteView = remote;
        this.localView = local;
        if (local != null && localVideo != null) {
            localVideo.addSink(local);
            local.setMirror(true);
        }
        if (remote != null && remoteVideo != null) remoteVideo.addSink(remote);
        applySwap();
    }

    public void unbindRenderers() {
        if (localView != null && localVideo != null) localVideo.removeSink(localView);
        if (remoteView != null && remoteVideo != null) remoteVideo.removeSink(remoteView);
        localView = null;
        remoteView = null;
    }

    /** 谁占满屏：只有本地的画面尺寸与层级互换，视频轨本身不动。 */
    private void applySwap() {
        // 具体布局由 CallActivity 按 swapped() 摆放；这里只负责通知重排
        final Listener l = listener;
        if (l != null) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    l.onCall();
                }
            });
        }
    }

    // ================= 收信令 =================

    /** hub 上收到的 {type:'call', ...} 事件，主线程调用。 */
    public void onHubEvent(Map<String, Object> ev) {
        if (ev == null) return;
        final String t = Json.str(ev.get("t"), "");
        final String id = Json.str(ev.get("call"), "");
        final String from = Json.str(ev.get("from"), "");
        if (t.isEmpty() || id.isEmpty()) return;

        if ("invite".equals(t)) {
            if ("video".equals(Json.str(ev.get("media"), "audio"))) {
                // 视频那条道暂时下线：不弹界面，直接回绝，免得对方对着振铃白等
                sendTo(from, id, "reject", null);
                return;
            }
            if (busy()) {
                // 忙线：直接回绝，别让对方对着振铃等 45 秒
                sendTo(from, id, "reject", null);
                return;
            }
            callId = id;
            peerId = from;
            peerName = Json.str(ev.get("from_name"), "通话");
            media = "audio";
            session = Session.load();
            polite = session == null || session.userId == null || session.userId.compareTo(from) > 0;
            st = IN;
            redealt = false;
            swapped = false;
            muted = false;
            camOff = false;
            videoEnded = false;
            startedAt = 0;
            sub = "video".equals(media) ? "邀请你视频通话" : "邀请你语音通话";
            tip = "";
            pendingCand.clear();
            remoteSet = false;
            ping();
            openIncomingUi();
            return;
        }
        if (!id.equals(callId)) {
            // 旧通话的残留信令（比如刚挂断那通的 desc）直接丢
            if ("end".equals(t) || "cancel".equals(t) || "reject".equals(t)) return;
            return;
        }

        if ("accept".equals(t)) {
            if (OUT.equals(st)) {
                cancel(ringTimer);
                st = CONN;
                setSub("正在接通…");
            }
            return;
        }
        if ("reject".equals(t)) {
            teardown(busy() ? "对方拒绝了" : "");
            return;
        }
        if ("cancel".equals(t)) {
            teardown(IN.equals(st) ? "对方取消了通话" : "");
            return;
        }
        if ("end".equals(t)) {
            teardown("通话已结束");
            return;
        }
        if ("desc".equals(t)) {
            Map<String, Object> sdp = ImApi.asMap(ev.get("sdp"));
            if (sdp == null) return;
            final String type = Json.str(sdp.get("type"), "");
            final String raw = Json.str(sdp.get("sdp"), "");
            if (raw.isEmpty()) return;
            SessionDescription d = new SessionDescription(
                    "offer".equals(type) ? SessionDescription.Type.OFFER : SessionDescription.Type.ANSWER, raw);
            if ("offer".equals(type)) {
                pendingOffer = d;
                // 接听流程里已经把 pc 建好了就直接喂进去
                if (CONN.equals(st) || LIVE.equals(st)) applyPendingOffer();
            } else if (pc != null && (OUT.equals(st) || CONN.equals(st) || LIVE.equals(st))) {
                pc.setRemoteDescription(new SetObs("answer"), d);
                remoteSet = true;
                flushCandidates();
            }
            return;
        }
        if ("ice".equals(t)) {
            Map<String, Object> c = ImApi.asMap(ev.get("candidate"));
            if (c == null) return;
            IceCandidate ic = new IceCandidate(
                    Json.str(c.get("sdpMid"), "0"),
                    (int) Json.num(c.get("sdpMLineIndex"), 0),
                    Json.str(c.get("candidate"), ""));
            if (pc == null || !remoteSet) {
                pendingCand.add(ic);
            } else {
                try {
                    pc.addIceCandidate(ic);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void openIncomingUi() {
        // 先把通知发出去：这是唯一不会被系统静默拦掉的通道。
        // 后台启动 Activity 被拦时 startActivity() 不抛异常、只是没反应，
        // 以前靠 try/catch 判断「有没有打开」会误判成成功，于是通知也被跳过 —— 结果什么都没有。
        try {
            Notifier.incomingCall(app, peerName, media);
        } catch (Throwable ignored) {
        }
        try {
            android.content.Intent i = new android.content.Intent(app, CallActivity.class);
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra("mode", "in");
            app.startActivity(i);
        } catch (Throwable ignored) {
            // 真正的拦下（部分 ROM 会抛 SecurityException）也不要紧，上面那条通知还在
        }
    }

    // ================= 内部：媒体 =================

    private void startMedia(boolean withVideo) throws Exception {
        if (audioSource == null) {
            audioSource = factory.createAudioSource(new MediaConstraints());
            localAudio = factory.createAudioTrack("yaonet-audio", audioSource);
            localAudio.setEnabled(!muted);
        }
        if (!withVideo || videoSource != null) return;
        CameraEnumerator ce = Camera2Enumerator.isSupported(app)
                ? new Camera2Enumerator(app)
                : new org.webrtc.Camera1Enumerator(true);
        for (String name : ce.getDeviceNames()) {
            if (ce.isFrontFacing(name)) {
                capturer = ce.createCapturer(name, null);
                break;
            }
        }
        if (capturer == null) {
            for (String name : ce.getDeviceNames()) {
                capturer = ce.createCapturer(name, null);
                break;
            }
        }
        if (capturer == null) throw new IllegalStateException("这台设备没有可用的摄像头，改用语音通话吧");
        capHelper = SurfaceTextureHelper.create("yaonet-capture", eglBase.getEglBaseContext());
        videoSource = factory.createVideoSource(capturer.isScreencast());
        capturer.initialize(capHelper, app, videoSource.getCapturerObserver());
        try {
            capturer.startCapture(1280, 720, 30);
        } catch (Exception e) {
            capturer.startCapture(640, 480, 24);
        }
        localVideo = factory.createVideoTrack("yaonet-video", videoSource);
        localVideo.setEnabled(!camOff);
    }

    private List<PeerConnection.IceServer> fetchIce(boolean relay) throws Exception {
        List<PeerConnection.IceServer> out = new ArrayList<>();
        try {
            Map<String, Object> r = ensureApi().ice(relay);
            List<Object> list = Json.arr(r.get("ice"));
            for (Object o : list) {
                Map<String, Object> s = ImApi.asMap(o);
                if (s == null) continue;
                List<Object> urls = Json.arr(s.get("urls"));
                java.util.List<String> arr = new java.util.ArrayList<>();
                for (int i = 0; i < urls.size(); i++) arr.add(String.valueOf(urls.get(i)));
                PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(arr);
                String u = Json.str(s.get("username"), "");
                String p = Json.str(s.get("credential"), "");
                if (u.isEmpty()) p = Json.str(s.get("password"), "");
                if (!u.isEmpty()) b.setUsername(u);
                if (!p.isEmpty()) b.setPassword(p);
                out.add(b.createIceServer());
            }
        } catch (Exception ignored) {
        }
        if (out.isEmpty()) {
            for (String u : STUN_FALLBACK) out.add(PeerConnection.IceServer.builder(u).createIceServer());
        }
        return out;
    }

    // ================= 内部：PeerConnection =================

    private void buildPc(List<PeerConnection.IceServer> ice) {
        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(ice);
        cfg.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        cfg.iceCandidatePoolSize = 2;
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        pc = factory.createPeerConnection(cfg, new PcObs());
        if (pc == null) {
            teardown("建立连接失败");
            return;
        }
        remoteSet = false;
        pendingCand.clear();
        if (localAudio != null) pc.addTrack(localAudio);
        if (localVideo != null) {
            pc.addTrack(localVideo);
            if (localView != null) {
                localVideo.addSink(localView);
                localView.setMirror(true);
            }
        }
        routeAudio();
    }

    private void createOffer() {
        pc.createOffer(new SdpCreate() {
            @Override
            public void onCreateSuccess(final SessionDescription d) {
                pc.setLocalDescription(new SetObs("offer"), d);
            }
        }, new MediaConstraints());
    }

    private void answerWithOffer() {
        if (pendingOffer != null) {
            applyPendingOffer();
        } else {
            setTip("等对方的画面参数…");
        }
    }

    private void applyPendingOffer() {
        final SessionDescription d = pendingOffer;
        if (d == null || pc == null) return;
        pendingOffer = null;
        pc.setRemoteDescription(new SetObs("offer-remote") {
            @Override
            public void onSetSuccess() {
                remoteSet = true;
                flushCandidates();
                pc.createAnswer(new SdpCreate() {
                    @Override
                    public void onCreateSuccess(SessionDescription ans) {
                        pc.setLocalDescription(new SetObs("answer"), ans);
                    }
                }, new MediaConstraints());
            }
        }, d);
    }

    private void flushCandidates() {
        for (IceCandidate c : new ArrayList<>(pendingCand)) {
            try {
                pc.addIceCandidate(c);
            } catch (Exception ignored) {
            }
        }
        pendingCand.clear();
    }

    private class SdpCreate implements SdpObserver {
        @Override
        public void onCreateSuccess(SessionDescription d) {
        }

        @Override
        public void onSetSuccess() {
        }

        @Override
        public void onCreateFailure(String s) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    teardown("协商失败");
                }
            });
        }

        @Override
        public void onSetFailure(String s) {
        }
    }

    private class SetObs implements SdpObserver {
        private final String kind;

        SetObs(String kind) {
            this.kind = kind;
        }

        @Override
        public void onCreateSuccess(SessionDescription d) {
        }

        @Override
        public void onSetSuccess() {
            final String k = kind;
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (!"offer".equals(k) || pc == null) return;
                    SessionDescription local = pc.getLocalDescription();
                    if (local == null) return;
                    Map<String, Object> sdp = new LinkedHashMap<>();
                    sdp.put("type", local.type.canonicalForm());
                    sdp.put("sdp", local.description);
                    Map<String, Object> extra = new LinkedHashMap<>();
                    extra.put("sdp", sdp);
                    extra.put("polite", polite);
                    send("desc", extra);
                    Map<String, Object> inv = new LinkedHashMap<>();
                    inv.put("media", media);
                    send("invite", inv);
                }
            });
        }

        @Override
        public void onCreateFailure(String s) {
        }

        @Override
        public void onSetFailure(String s) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if ("answer".equals(kind)) return; // answer 落地失败就交给 ICE 超时收尾
                    teardown("协商失败");
                }
            });
        }
    }

    private class PcObs implements PeerConnection.Observer {
        @Override
        public void onSignalingChange(PeerConnection.SignalingState s) {
        }

        @Override
        public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
            onIce(s);
        }

        @Override
        public void onConnectionChange(PeerConnection.PeerConnectionState s) {
            if (s == PeerConnection.PeerConnectionState.CONNECTED) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        goLive();
                    }
                });
            } else if (s == PeerConnection.PeerConnectionState.FAILED) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        fallback();
                    }
                });
            }
        }

        @Override
        public void onIceConnectionReceivingChange(boolean b) {
        }

        @Override
        public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
        }

        @Override
        public void onIceCandidate(final IceCandidate c) {
            Map<String, Object> cand = new LinkedHashMap<>();
            cand.put("candidate", c.sdp);
            cand.put("sdpMid", c.sdpMid);
            cand.put("sdpMLineIndex", c.sdpMLineIndex);
            cand.put("usernameFragment", c.sdpMid);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("candidate", cand);
            send("ice", extra);
        }

        @Override
        public void onIceCandidatesRemoved(IceCandidate[] cs) {
        }

        @Override
        public void onAddStream(MediaStream s) {
        }

        @Override
        public void onRemoveStream(MediaStream s) {
        }

        @Override
        public void onDataChannel(DataChannel d) {
        }

        @Override
        public void onRenegotiationNeeded() {
        }

        @Override
        public void onAddTrack(RtpReceiver r, MediaStream[] streams) {
            trackIn(r.track());
        }

        @Override
        public void onTrack(RtpTransceiver t) {
            if (t != null && t.getReceiver() != null) trackIn(t.getReceiver().track());
        }
    }

    private void trackIn(MediaStreamTrack t) {
        if (!(t instanceof VideoTrack)) return;
        remoteVideo = (VideoTrack) t;
        videoEnded = false;
        final VideoTrack vt = remoteVideo;
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (remoteView != null) vt.addSink(remoteView);
                final Listener l = listener;
                if (l != null) l.onRemoteVideo(vt);
                ping();
            }
        });
    }

    private void onIce(PeerConnection.IceConnectionState s) {
        if (s == PeerConnection.IceConnectionState.FAILED) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    fallback();
                }
            });
        } else if (s == PeerConnection.IceConnectionState.DISCONNECTED) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (LIVE.equals(st)) setSub("连接不稳…");
                    final String stThen = st;
                    ui.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (IDLE.equals(st) || pc == null) return;
                            // 4 秒内自己恢复了就不动它，还断着才去要中继
                            if (st.equals(stThen)) fallback();
                        }
                    }, 4000);
                }
            });
        }
    }

    private void goLive() {
        if (IDLE.equals(st)) return;
        if (LIVE.equals(st)) return;
        st = LIVE;
        startedAt = System.currentTimeMillis();
        setTip("");
        startTicker();
        ping();
    }

    private void startTicker() {
        cancel(tick);
        tick = new Runnable() {
            @Override
            public void run() {
                if (!LIVE.equals(st)) return;
                sub = fmtDur(System.currentTimeMillis() - startedAt);
                ping();
                ui.postDelayed(tick, 1000);
            }
        };
        ui.post(tick);
    }

    private void fallback() {
        if (IDLE.equals(st)) return;
        if (!redealt) {
            redealt = true;
            setTip("直连没打通，正在接中继…");
            Ui.io.execute(new Runnable() {
                @Override
                public void run() {
                    final boolean[] ok = {false};
                    try {
                        List<PeerConnection.IceServer> ice = fetchIce(true);
                        final List<PeerConnection.IceServer> fice = ice;
                        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(fice);
                        cfg.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
                        cfg.iceCandidatePoolSize = 2;
                        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (pc == null) return;
                                boolean hasTurn = false;
                                for (PeerConnection.IceServer s : fice) {
                                    for (String u : s.urls) if (u.startsWith("turn")) hasTurn = true;
                                }
                                if (!hasTurn) {
                                    setTip("双方网络限制太严，中继也没配，这通接不通");
                                    scheduleTeardown("", 3600);
                                    return;
                                }
                                PeerConnection.RTCConfiguration c2 = new PeerConnection.RTCConfiguration(fice);
                                c2.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
                                c2.iceCandidatePoolSize = 2;
                                c2.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
                                pc.setConfiguration(c2);
                                pc.restartIce();
                                failTimer = new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!LIVE.equals(st)) teardown("中继也没接通");
                                    }
                                };
                                ui.postDelayed(failTimer, 20000);
                            }
                        });
                        ok[0] = true;
                    } catch (Exception ignored) {
                    }
                    if (!ok[0]) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                setTip("中继凭据取不到，这通接不通");
                                scheduleTeardown("", 3600);
                            }
                        });
                    }
                }
            });
        } else if (failTimer == null) {
            failTimer = new Runnable() {
                @Override
                public void run() {
                    if (!LIVE.equals(st)) teardown("中继也没接通");
                }
            };
            ui.postDelayed(failTimer, 20000);
        }
    }

    // ================= 内部：收尾 =================

    private void scheduleTeardown(final String reason, final long ms) {
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                teardown(reason);
            }
        }, ms);
    }

    /**
     * 不看状态，只要还握着媒体就拆掉。给「任务被划掉」「服务被杀」「页面销毁」这类
     * 收不到正常挂断信令的场景兜底——这些场景下麦克风会被一直占着。
     */
    public void forceRelease() {
        boolean hasMedia = pc != null || localAudio != null || audioSource != null
                || capturer != null || localVideo != null || remoteVideo != null
                || factory != null || adm != null;
        if (!busy() && !hasMedia) return;
        teardown("");
    }

    public void teardown(String reason) {
        cancel(ringTimer);
        cancel(failTimer);
        cancel(tick);
        ringTimer = failTimer = tick = null;

        if (localView != null && localVideo != null) localVideo.removeSink(localView);
        if (remoteView != null && remoteVideo != null) remoteVideo.removeSink(remoteView);

        try {
            if (pc != null) {
                pc.close();
                pc.dispose();        // close 只是断连，native 对象要 dispose 才真的放掉
            }
        } catch (Exception ignored) {
        }
        pc = null;
        if (localVideo != null) {
            localVideo.dispose();
            localVideo = null;
        }
        if (remoteVideo != null) {
            remoteVideo.dispose();
            remoteVideo = null;
        }
        if (videoSource != null) {
            videoSource.dispose();
            videoSource = null;
        }
        if (capturer != null) {
            try {
                capturer.stopCapture();
            } catch (Exception ignored) {
            }
            capturer.dispose();
            capturer = null;
        }
        if (capHelper != null) {
            capHelper.dispose();
            capHelper = null;
        }
        // 音频链路按通话建、按通话拆。以前为了省事留着复用，代价是挂断后
        // WebRTC 的录音端仍然握着 AudioRecord，系统层面这个应用一直在用麦克风。
        if (localAudio != null) {
            try {
                localAudio.setEnabled(false);
                localAudio.dispose();
            } catch (Exception ignored) {
            }
            localAudio = null;
        }
        if (audioSource != null) {
            try {
                audioSource.dispose();
            } catch (Exception ignored) {
            }
            audioSource = null;
        }
        if (adm != null) {
            try {
                adm.requestStopRecording();   // 先让采集线程停
            } catch (Exception ignored) {
            }
        }
        // 再往下拆引擎：ADM 和 factory 里各有一份 native 音频对象，
        // 拆掉它们才是"这个进程不再持有麦克风"的硬保证。下一次通话会重建（几百毫秒）。
        if (factory != null) {
            try {
                factory.dispose();
            } catch (Exception ignored) {
            }
            factory = null;
        }
        if (adm != null) {
            try {
                adm.release();
            } catch (Exception ignored) {
            }
            adm = null;
        }

        pendingOffer = null;
        pendingCand.clear();
        remoteSet = false;
        st = IDLE;
        startedAt = 0;
        sub = "";
        tip = "";
        hangReason = reason == null ? "" : reason;
        restoreAudio();
        ping();
    }

    private void cancel(Runnable r) {
        if (r != null) ui.removeCallbacks(r);
    }

    // ================= 音频路由 =================

    private void routeAudio() {
        try {
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            // 视频通话走外放，语音通话走听筒（和系统拨号器一致）
            am.setSpeakerphoneOn("video".equals(media));
        } catch (Exception ignored) {
        }
    }

    private void restoreAudio() {
        try {
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            am.setSpeakerphoneOn(false);
            am.setMode(AudioManager.MODE_NORMAL);
        } catch (Exception ignored) {
        }
    }

    // ================= 收发 =================

    private void send(String type, Map<String, Object> extra) {
        if (peerId == null || callId == null) return;
        sendTo(peerId, callId, type, extra);
    }

    private void sendTo(final String to, final String id, final String type, final Map<String, Object> extra) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    ensureApi().callSignal(to, id, type, extra);
                } catch (Exception ignored) {
                }
            }
        });
    }

    public static String fmtDur(long ms) {
        long s = Math.max(0, ms / 1000);
        long m = s / 60;
        long h = m / 60;
        if (h > 0) {
            return String.format(java.util.Locale.CHINA, "%d:%02d:%02d", h, m % 60, s % 60);
        }
        return String.format(java.util.Locale.CHINA, "%d:%02d", m, s % 60);
    }
}
