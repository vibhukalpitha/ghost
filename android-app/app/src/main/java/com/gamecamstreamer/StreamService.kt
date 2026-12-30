package com.gamecamstreamer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

class StreamService : Service() {

    companion object {
        const val ACTION_CONNECT = "com.gamecamstreamer.CONNECT"
        const val ACTION_DISCONNECT = "com.gamecamstreamer.DISCONNECT"
        const val ACTION_STATUS_UPDATE = "com.gamecamstreamer.STATUS_UPDATE"
        const val EXTRA_SERVER_URL = "server_url"
        const val EXTRA_STATUS = "status"
        const val EXTRA_CONNECTED = "connected"

        private const val CHANNEL_ID = "gamecamstreamer_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private val client = OkHttpClient()
    private var webSocket: WebSocket? = null

    private var eglBase: EglBase? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var videoCapturer: VideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var localAudioTrack: AudioTrack? = null
    private var isFrontCamera = true

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        initWebRtc()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val url = intent.getStringExtra(EXTRA_SERVER_URL) ?: return START_NOT_STICKY
                startForeground(NOTIFICATION_ID, buildNotification("Connected to signaling server"))
                connectWebSocket(url)
            }
            ACTION_DISCONNECT -> {
                stopStreaming()
                webSocket?.close(1000, "User disconnected")
                webSocket = null
                broadcastStatus("Disconnected", false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        stopStreaming()
        webSocket?.close(1000, "Service destroyed")
        peerConnectionFactory?.dispose()
        eglBase?.release()
    }

    private fun initWebRtc() {
        eglBase = EglBase.create()
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(this)
                .createInitializationOptions()
        )
        val encoderFactory = DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase!!.eglBaseContext)
        peerConnectionFactory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
    }

    private fun connectWebSocket(url: String) {
        webSocket?.close(1000, "Reconnecting")
        broadcastStatus("Connecting...", false)

        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                ws.send(JSONObject().apply {
                    put("type", "register")
                    put("role", "phone")
                }.toString())
                broadcastStatus("Online (Idle)", true)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                val msg = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }

                when (msg.optString("action")) {
                    "START_STREAM" -> startStreaming()
                    "STOP_STREAM" -> stopStreaming()
                    "SWITCH_CAMERA" -> switchCamera()
                }

                when (msg.optString("type")) {
                    "answer" -> {
                        val sdpObj = msg.optJSONObject("sdp") ?: msg
                        val sdp = SessionDescription(
                            SessionDescription.Type.ANSWER,
                            sdpObj.optString("sdp")
                        )
                        peerConnection?.setRemoteDescription(SimpleSdpObserver(), sdp)
                    }
                    "candidate" -> {
                        val candObj = msg.optJSONObject("candidate") ?: return
                        val candidate = IceCandidate(
                            candObj.optString("sdpMid"),
                            candObj.optInt("sdpMLineIndex"),
                            candObj.optString("candidate")
                        )
                        peerConnection?.addIceCandidate(candidate)
                    }
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                stopStreaming()
                broadcastStatus("Disconnected", false)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                stopStreaming()
                broadcastStatus("Connection failed", false)
            }
        })
    }

    private fun startStreaming() {
        if (peerConnection != null) return

        val factory = peerConnectionFactory ?: return
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
        )
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers)

        peerConnection = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                val payload = JSONObject().apply {
                    put("type", "candidate")
                    put("candidate", JSONObject().apply {
                        put("sdpMid", candidate.sdpMid)
                        put("sdpMLineIndex", candidate.sdpMLineIndex)
                        put("candidate", candidate.sdp)
                    })
                }
                webSocket?.send(payload.toString())
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(channel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        })

        videoCapturer = createFrontCameraCapturer()
        if (videoCapturer != null) {
            surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase!!.eglBaseContext)
            videoSource = factory.createVideoSource(videoCapturer!!.isScreencast)
            videoCapturer!!.initialize(surfaceTextureHelper, this, videoSource!!.capturerObserver)
            videoCapturer!!.startCapture(640, 480, 30)
            localVideoTrack = factory.createVideoTrack("ARDAMSv0", videoSource)
            peerConnection?.addTrack(localVideoTrack, listOf("ARDAMS"))
        }

        audioSource = factory.createAudioSource(MediaConstraints())
        localAudioTrack = factory.createAudioTrack("ARDAMSa0", audioSource)
        peerConnection?.addTrack(localAudioTrack, listOf("ARDAMS"))

        peerConnection?.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                peerConnection?.setLocalDescription(SimpleSdpObserver(), sdp)
                val payload = JSONObject().apply {
                    put("type", "offer")
                    put("sdp", JSONObject().apply {
                        put("type", "offer")
                        put("sdp", sdp.description)
                    })
                }
                webSocket?.send(payload.toString())
                broadcastStatus("Streaming", true)
            }
        }, MediaConstraints())
    }

    private fun switchCamera() {
        val capturer = videoCapturer as? CameraVideoCapturer ?: return
        isFrontCamera = !isFrontCamera
        val enumerator = Camera2Enumerator(this)
        val targetName = enumerator.deviceNames.firstOrNull { name ->
            if (isFrontCamera) enumerator.isFrontFacing(name) else enumerator.isBackFacing(name)
        }
        val handler = object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFront: Boolean) {}
            override fun onCameraSwitchError(error: String?) {}
        }
        if (targetName != null) {
            capturer.switchCamera(handler, targetName)
        } else {
            capturer.switchCamera(handler)
        }
    }

    private fun stopStreaming() {
        try {
            videoCapturer?.stopCapture()
        } catch (_: Exception) {
        }
        videoCapturer?.dispose()
        videoCapturer = null

        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null

        localVideoTrack?.dispose()
        localVideoTrack = null
        videoSource?.dispose()
        videoSource = null

        localAudioTrack?.dispose()
        localAudioTrack = null
        audioSource?.dispose()
        audioSource = null

        peerConnection?.close()
        peerConnection = null

        if (webSocket != null) {
            broadcastStatus("Online (Idle)", true)
        }
    }

    private fun createFrontCameraCapturer(): VideoCapturer? {
        val enumerator = Camera2Enumerator(this)
        for (deviceName in enumerator.deviceNames) {
            if (enumerator.isFrontFacing(deviceName)) {
                return enumerator.createCapturer(deviceName, null)
            }
        }
        return null
    }

    private fun broadcastStatus(status: String, connected: Boolean) {
        val intent = Intent(ACTION_STATUS_UPDATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS, status)
            putExtra(EXTRA_CONNECTED, connected)
        }
        sendBroadcast(intent)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "GameCamStreamer Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("GameCamStreamer")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
