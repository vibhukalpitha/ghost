import { useEffect, useRef, useState, useCallback } from 'react';

const RTC_CONFIG = {
  iceServers: [{ urls: 'stun:stun.l.google.com:19302' }],
};

export default function App() {
  const [wsUrl, setWsUrl] = useState('ws://192.168.1.203:8081');
  const [serverConnected, setServerConnected] = useState(false);
  const [phoneOnline, setPhoneOnline] = useState(false);
  const [isStreaming, setIsStreaming] = useState(false);
  const [isMuted, setIsMuted] = useState(false);
  const [volume, setVolume] = useState(1);

  const wsRef = useRef(null);
  const pcRef = useRef(null);
  const videoRef = useRef(null);
  const pendingCandidatesRef = useRef([]);

  const cleanupPeerConnection = useCallback(() => {
    if (pcRef.current) {
      pcRef.current.ontrack = null;
      pcRef.current.onicecandidate = null;
      pcRef.current.onconnectionstatechange = null;
      pcRef.current.close();
      pcRef.current = null;
    }
    pendingCandidatesRef.current = [];
    if (videoRef.current) {
      videoRef.current.srcObject = null;
    }
    setIsStreaming(false);
  }, []);

  const sendWs = useCallback((payload) => {
    if (wsRef.current && wsRef.current.readyState === WebSocket.OPEN) {
      wsRef.current.send(JSON.stringify(payload));
    }
  }, []);

  const createPeerConnection = useCallback(() => {
    cleanupPeerConnection();
    const pc = new RTCPeerConnection(RTC_CONFIG);

    pc.ontrack = (event) => {
      if (videoRef.current && event.streams[0]) {
        videoRef.current.srcObject = event.streams[0];
        setIsStreaming(true);
      }
    };

    pc.onicecandidate = (event) => {
      if (event.candidate) {
        sendWs({
          type: 'candidate',
          candidate: event.candidate,
        });
      }
    };

    pc.onconnectionstatechange = () => {
      if (pc.connectionState === 'disconnected' || pc.connectionState === 'failed' || pc.connectionState === 'closed') {
        setIsStreaming(false);
      }
    };

    pcRef.current = pc;
    return pc;
  }, [cleanupPeerConnection, sendWs]);

  const handleOffer = useCallback(async (offer) => {
    const pc = createPeerConnection();
    await pc.setRemoteDescription(new RTCSessionDescription(offer));

    for (const candidate of pendingCandidatesRef.current) {
      await pc.addIceCandidate(new RTCIceCandidate(candidate));
    }
    pendingCandidatesRef.current = [];

    const answer = await pc.createAnswer();
    await pc.setLocalDescription(answer);
    sendWs({ type: 'answer', sdp: answer });
  }, [createPeerConnection, sendWs]);

  const handleCandidate = useCallback(async (candidate) => {
    if (!candidate) return;
    const pc = pcRef.current;
    if (pc && pc.remoteDescription) {
      await pc.addIceCandidate(new RTCIceCandidate(candidate));
    } else {
      pendingCandidatesRef.current.push(candidate);
    }
  }, []);

  const connect = useCallback(() => {
    if (wsRef.current) {
      wsRef.current.close();
    }

    const ws = new WebSocket(wsUrl);
    wsRef.current = ws;

    ws.onopen = () => {
      setServerConnected(true);
      ws.send(JSON.stringify({ type: 'register', role: 'viewer' }));
    };

    ws.onmessage = async (event) => {
      let msg;
      try {
        msg = JSON.parse(event.data);
      } catch {
        return;
      }

      if (msg.type === 'phone_status') {
        setPhoneOnline(Boolean(msg.online));
        if (!msg.online) {
          cleanupPeerConnection();
        }
      } else if (msg.type === 'offer') {
        await handleOffer(msg.sdp || msg);
      } else if (msg.type === 'candidate') {
        await handleCandidate(msg.candidate);
      }
    };

    ws.onclose = () => {
      setServerConnected(false);
      setPhoneOnline(false);
      cleanupPeerConnection();
    };

    ws.onerror = () => {
      ws.close();
    };
  }, [wsUrl, cleanupPeerConnection, handleOffer, handleCandidate]);

  const disconnect = useCallback(() => {
    if (wsRef.current) {
      wsRef.current.close();
      wsRef.current = null;
    }
    cleanupPeerConnection();
  }, [cleanupPeerConnection]);

  const handleStartStream = () => {
    sendWs({ action: 'START_STREAM' });
  };

  const handleStopStream = () => {
    sendWs({ action: 'STOP_STREAM' });
    cleanupPeerConnection();
  };

  const handleSwitchCamera = () => {
    sendWs({ action: 'SWITCH_CAMERA' });
  };

  const toggleMute = () => {
    const nextMuted = !isMuted;
    setIsMuted(nextMuted);
    if (videoRef.current) {
      videoRef.current.muted = nextMuted;
    }
  };

  const handleVolumeChange = (e) => {
    const nextVol = parseFloat(e.target.value);
    setVolume(nextVol);
    if (videoRef.current) {
      videoRef.current.volume = nextVol;
      if (nextVol > 0 && isMuted) {
        setIsMuted(false);
        videoRef.current.muted = false;
      }
    }
  };

  useEffect(() => {
    return () => {
      disconnect();
    };
  }, [disconnect]);

  const phoneStatusLabel = !phoneOnline
    ? 'Offline'
    : isStreaming
      ? 'Streaming'
      : 'Online';

  const phoneDotClass = !phoneOnline
    ? 'red'
    : isStreaming
      ? 'green'
      : 'amber';

  return (
    <div className="app">
      <header className="header">
        <h1 className="title">GameCamStreamer</h1>
        <div className="badges">
          <span className="badge">
            <span className={`dot ${serverConnected ? 'green' : 'red'}`} />
            Server: {serverConnected ? 'Connected' : 'Disconnected'}
          </span>
          <span className="badge">
            <span className={`dot ${phoneDotClass}`} />
            Phone: {phoneStatusLabel}
          </span>
        </div>
      </header>

      <div className="bar">
        <input
          className="input"
          type="text"
          value={wsUrl}
          onChange={(e) => setWsUrl(e.target.value)}
          disabled={serverConnected}
          placeholder="ws://localhost:8080"
        />
        {!serverConnected ? (
          <button className="btn btn-primary" onClick={connect}>
            Connect
          </button>
        ) : (
          <button className="btn" onClick={disconnect}>
            Disconnect
          </button>
        )}
      </div>

      <div className="video-card">
        <video
          ref={videoRef}
          className="video-el"
          autoPlay
          playsInline
          muted={isMuted}
        />
        {!isStreaming && (
          <div className="placeholder">
            <span>Waiting for stream...</span>
          </div>
        )}
      </div>

      <div className="controls">
        <div className="control-group">
          <button
            className="btn btn-primary"
            onClick={handleStartStream}
            disabled={!serverConnected || !phoneOnline || isStreaming}
          >
            Start Camera &amp; Mic
          </button>
          <button
            className="btn btn-danger"
            onClick={handleStopStream}
            disabled={!serverConnected || !isStreaming}
          >
            Stop Stream
          </button>
          <button
            className="btn"
            onClick={handleSwitchCamera}
            disabled={!serverConnected || !isStreaming}
          >
            Switch Camera
          </button>
        </div>

        <div className="control-group">
          <button className="btn" onClick={toggleMute}>
            {isMuted ? 'Unmute' : 'Mute'}
          </button>
          <input
            className="volume-slider"
            type="range"
            min="0"
            max="1"
            step="0.05"
            value={isMuted ? 0 : volume}
            onChange={handleVolumeChange}
            aria-label="Volume"
          />
        </div>
      </div>
    </div>
  );
}
