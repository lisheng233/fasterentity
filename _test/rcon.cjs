// Minimal RCON client for dev-server testing.
// usage: node rcon.cjs "cmd1" "cmd2" ...
const net = require('net');

const args = process.argv.slice(2);
const host = process.env.RCON_HOST || '127.0.0.1';
const port = parseInt(process.env.RCON_PORT || '25575', 10);
const pass = process.env.RCON_PASS || 'efptest';
const delayMs = parseInt(process.env.RCON_DELAY || '700', 10);

function encode(id, type, body) {
    const payload = Buffer.from(body, 'utf8');
    // total = 4(len) + 4(id) + 4(type) + payload + 2(null); len field = 4+4+payload+2
    const buf = Buffer.alloc(14 + payload.length);
    buf.writeInt32LE(10 + payload.length, 0);
    buf.writeInt32LE(id, 4);
    buf.writeInt32LE(type, 8);
    payload.copy(buf, 12);
    return buf;
}

const socket = net.connect(port, host);
let buffer = Buffer.alloc(0);
const pending = [];
let loginId = 1;
let seq = 1;
let loggedIn = false;

const globalTimeout = setTimeout(() => {
    console.error('[rcon] timeout');
    process.exit(2);
}, 30000);

socket.on('data', (chunk) => {
    buffer = Buffer.concat([buffer, chunk]);
    while (buffer.length >= 4) {
        const len = buffer.readInt32LE(0);
        if (buffer.length < 4 + len) break;
        const packet = buffer.subarray(4, 4 + len);
        buffer = buffer.subarray(4 + len);
        const id = packet.readInt32LE(0);
        const type = packet.readInt32LE(4);
        const body = packet.subarray(8, Math.max(8, packet.length - 2)).toString('utf8');
        if (pending.length && pending[0].id === id) {
            const p = pending.shift();
            p.resolve(body);
        } else if (id === -1) {
            console.error('[rcon] auth failed');
            process.exit(3);
        } else {
            console.log(`[rcon id=${id} type=${type}] ${body}`);
        }
    }
});

function send(id, type, body) {
    return new Promise((resolve) => {
        pending.push({ id, resolve });
        socket.write(encode(id, type, body));
    });
}

socket.on('connect', async () => {
    await send(loginId, 3, pass);
    loggedIn = true;
    console.log('[rcon] logged in');
    for (const cmd of args) {
        const id = ++seq;
        let out = '';
        try {
            out = await send(id, 2, cmd);
        } catch (e) {
            console.error('[rcon] send failed', e);
            break;
        }
        console.log(`> ${cmd}`);
        if (out && out.trim()) {
            console.log(out.trim());
        }
        await new Promise((r) => setTimeout(r, delayMs));
    }
    clearTimeout(globalTimeout);
    socket.end();
    process.exit(0);
});

socket.on('error', (e) => {
    console.error('[rcon] error', e.message);
    process.exit(1);
});
