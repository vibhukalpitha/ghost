const { WebSocketServer, WebSocket } = require('ws');

const PORT = process.env.PORT || 8081;
const HOST = '0.0.0.0';

const wss = new WebSocketServer({ port: PORT, host: HOST });

const clients = {
  phone: null,
  viewer: null,
};

function sendJson(ws, payload) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(payload));
  }
}

function broadcastPhoneStatus() {
  const online = Boolean(clients.phone && clients.phone.readyState === WebSocket.OPEN);
  sendJson(clients.viewer, { type: 'phone_status', online });
}

wss.on('listening', () => {
  console.log(`[Signaling] Server listening on ws://${HOST}:${PORT}`);
});

wss.on('connection', (ws, req) => {
  const clientIp = req.socket.remoteAddress;
  console.log(`[Connect] New connection from ${clientIp}`);

  ws.on('message', (raw) => {
    let msg;
    try {
      msg = JSON.parse(raw.toString());
    } catch (err) {
      console.warn('[Warning] Received invalid JSON:', raw.toString());
      return;
    }

    // Role registration
    if (msg.type === 'register' && (msg.role === 'phone' || msg.role === 'viewer')) {
      ws.role = msg.role;
      clients[msg.role] = ws;
      console.log(`[Register] Client registered as "${msg.role}" (${clientIp})`);

      if (msg.role === 'viewer' || msg.role === 'phone') {
        broadcastPhoneStatus();
      }
      return;
    }

    // Control actions from viewer -> phone
    if (msg.action === 'START_STREAM' || msg.action === 'STOP_STREAM' || msg.action === 'SWITCH_CAMERA') {
      console.log(`[Command] ${ws.role || 'unknown'} -> phone: ${msg.action}`);
      if (clients.phone && clients.phone.readyState === WebSocket.OPEN) {
        sendJson(clients.phone, { action: msg.action });
      } else {
        console.warn(`[Warning] Cannot forward ${msg.action}: phone is offline`);
      }
      return;
    }

    // WebRTC signaling relay ("offer", "answer", "candidate")
    if (msg.type === 'offer' || msg.type === 'answer' || msg.type === 'candidate') {
      const targetRole = ws.role === 'phone' ? 'viewer' : 'phone';
      const target = clients[targetRole];
      if (target && target.readyState === WebSocket.OPEN) {
        sendJson(target, msg);
      } else {
        console.warn(`[Warning] Cannot relay "${msg.type}": ${targetRole} is offline`);
      }
      return;
    }

    console.log('[Message] Unhandled message:', msg);
  });

  ws.on('close', () => {
    console.log(`[Disconnect] ${ws.role || 'unregistered'} disconnected (${clientIp})`);
    if (ws.role && clients[ws.role] === ws) {
      clients[ws.role] = null;
      if (ws.role === 'phone') {
        broadcastPhoneStatus();
      }
    }
  });

  ws.on('error', (err) => {
    console.error(`[Error] ${ws.role || 'unregistered'}:`, err.message);
  });
});
