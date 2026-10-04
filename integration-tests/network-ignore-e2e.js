const mc = require('minecraft-protocol');
const fs = require('node:fs');
const net = require('node:net');

const host = process.env.MC_HOST || '127.0.0.1';
const port = Number(process.env.MC_PORT || 28665);
const version = process.env.MC_VERSION || '26.2';
const phase = process.argv[2] || 'before-restart';
const names = {
  viewer: process.env.MC_IGNORE_VIEWER || 'LunaIgnoreA',
  sender: process.env.MC_IGNORE_SENDER || 'LunaIgnoreB',
  observer: process.env.MC_IGNORE_OBSERVER || 'LunaIgnoreC'
};
const clients = [];
const received = new Map();
const rconStatePath = process.env.MC_TEST_STATE;

const sleep = (milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds));

function connect(username) {
  return new Promise((resolve, reject) => {
    const client = mc.createClient({ host, port, username, auth: 'offline', version });
    clients.push(client);
    received.set(username, []);
    client._lcE2EUsername = username;
    client._lcE2EConnected = false;
    client._lcE2EExpectedEnd = false;
    client._lcE2EFailure = null;
    const timeout = setTimeout(() => reject(new Error(`${username} login timed out`)), 25000);
    const capture = (kind, packet) => {
      const entry = { kind, raw: JSON.stringify(packet) };
      received.get(username).push(entry);
      console.log(`CHAT ${username} ${kind} ${entry.raw}`);
    };
    for (const kind of ['playerChat', 'systemChat', 'disguisedChat', 'chat']) {
      client.on(kind, (packet) => capture(kind, packet));
    }
    client.on('state', (next) => {
      if (next === mc.states.PLAY) {
        client._lcE2EConnected = true;
        clearTimeout(timeout);
        resolve(client);
      }
    });
    client.on('error', (error) => {
      if (!client._lcE2EConnected) {
        clearTimeout(timeout);
        reject(error);
      } else {
        client._lcE2EFailure = error;
      }
      console.error(`CLIENT_ERROR ${username} ${error.message}`);
    });
    client.on('end', (reason) => {
      if (client._lcE2EConnected && !client._lcE2EExpectedEnd) {
        client._lcE2EFailure = new Error(`connection ended unexpectedly: ${reason || 'no reason'}`);
      }
      console.log(`CLIENT_END ${username} ${reason || ''}`);
    });
  });
}

function hasMessage(username, fromIndex, needle) {
  return (received.get(username) || []).slice(fromIndex).some((entry) => entry.raw.includes(needle));
}

function countMessages(username, fromIndex, needle) {
  return (received.get(username) || []).slice(fromIndex).filter((entry) => entry.raw.includes(needle)).length;
}

function assertClientsHealthy() {
  for (const client of clients) {
    assert(client._lcE2EConnected, `${client._lcE2EUsername} is not connected`);
    assert(!client._lcE2EFailure,
      `${client._lcE2EUsername} connection failed: ${client._lcE2EFailure && client._lcE2EFailure.message}`);
  }
}

async function waitFor(username, fromIndex, needle, label, timeout = 10000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    assertClientsHealthy();
    if (hasMessage(username, fromIndex, needle)) return;
    await sleep(100);
  }
  throw new Error(`${label}: ${username} did not receive expected text ${needle}`);
}

async function assertMessageCount(username, fromIndex, needle, expected, label, settleMillis = 1500) {
  const end = Date.now() + settleMillis;
  while (Date.now() < end) {
    assertClientsHealthy();
    await sleep(100);
  }
  const actual = countMessages(username, fromIndex, needle);
  assert(actual === expected,
    `${label}: ${username} received ${actual} matching messages; expected ${expected}`);
}

async function waitForSilence(username, fromIndex, needle, label, duration = 1500) {
  const end = Date.now() + duration;
  while (Date.now() < end) {
    assertClientsHealthy();
    assert(!hasMessage(username, fromIndex, needle), `${label}: ${username} received hidden text ${needle}`);
    await sleep(100);
  }
}

function assert(condition, message) {
  if (!condition) throw new Error(message);
}

function rconPacket(id, type, body) {
  const payload = Buffer.from(body, 'utf8');
  const packet = Buffer.alloc(payload.length + 14);
  packet.writeInt32LE(payload.length + 10, 0);
  packet.writeInt32LE(id, 4);
  packet.writeInt32LE(type, 8);
  payload.copy(packet, 12);
  return packet;
}

function rconCommand(serverName, command) {
  if (!rconStatePath) throw new Error('MC_TEST_STATE must point to the isolated mctest state.json');
  const state = JSON.parse(fs.readFileSync(rconStatePath, 'utf8'));
  const server = state.servers.find((candidate) => candidate.name === serverName);
  if (!server) throw new Error(`RCON details not found for ${serverName}`);

  return new Promise((resolve, reject) => {
    const socket = net.createConnection({ host: '127.0.0.1', port: server.rcon_host_port });
    const authId = 41;
    const commandId = 42;
    let buffer = Buffer.alloc(0);
    let authenticated = false;
    const timeout = setTimeout(() => {
      socket.destroy();
      reject(new Error(`RCON timed out on ${serverName}`));
    }, 8000);
    const fail = (error) => {
      clearTimeout(timeout);
      socket.destroy();
      reject(error);
    };
    socket.on('error', fail);
    socket.on('connect', () => socket.write(rconPacket(authId, 3, server.rcon_password)));
    socket.on('data', (chunk) => {
      buffer = Buffer.concat([buffer, chunk]);
      while (buffer.length >= 4) {
        const packetLength = buffer.readInt32LE(0);
        if (buffer.length < packetLength + 4) break;
        const packet = buffer.subarray(0, packetLength + 4);
        buffer = buffer.subarray(packetLength + 4);
        const packetId = packet.readInt32LE(4);
        const body = packet.subarray(12, packet.length - 2).toString('utf8');
        if (!authenticated) {
          if (packetId === -1) return fail(new Error(`RCON authentication failed on ${serverName}`));
          if (packetId !== authId) return fail(new Error(`Unexpected RCON auth response on ${serverName}`));
          authenticated = true;
          socket.write(rconPacket(commandId, 2, command));
        } else if (packetId === commandId) {
          clearTimeout(timeout);
          socket.end();
          resolve(body);
          return;
        }
      }
    });
  });
}

async function runAs(server, player, command) {
  const response = await rconCommand(server, `lce2e as ${player} ${command}`);
  assert(response.includes('E2E_DISPATCH_OK'), `player command dispatch failed: ${response}`);
}

async function runChat(server, player, message) {
  const response = await rconCommand(server, `lce2e chat ${player} ${message}`);
  assert(response.includes('E2E_CHAT_OK'), `player chat dispatch failed: ${response}`);
}

async function main() {
  if (!['before-restart', 'after-restart'].includes(phase)) {
    throw new Error('phase must be before-restart or after-restart');
  }

  const viewer = await connect(names.viewer);
  // Paper's connection-throttle rejects multiple offline-mode users from the
  // same test-client IP when they join too close together.
  await sleep(5200);
  const sender = await connect(names.sender);
  await sleep(5200);
  const observer = await connect(names.observer);
  await sleep(4500);

  sender.chat('/server paper-2');
  await sleep(3000);

  if (phase === 'before-restart') {
    let cursor = received.get(names.viewer).length;
    await runAs('paper-1', names.viewer, `lunachat ignore ${names.sender}`);
    await waitFor(names.viewer, cursor, names.sender, 'ignore command acknowledgment');
    await sleep(500);

    cursor = received.get(names.viewer).length;
    await runAs('paper-1', names.viewer, 'lunachat ignore list');
    await waitFor(names.viewer, cursor, names.sender, 'ignore list');

    const hiddenMarker = `IGNORE-HIDDEN-${Date.now()}`;
    const senderCursor = received.get(names.sender).length;
    const viewerCursor = received.get(names.viewer).length;
    await runAs('paper-2', names.sender, `tell ${names.viewer} ${hiddenMarker}`);
    await waitFor(names.sender, senderCursor, hiddenMarker, 'successful private-message sender echo');
    await assertMessageCount(names.sender, senderCursor, hiddenMarker, 1, 'private-message sender echo');
    await waitForSilence(names.viewer, viewerCursor, hiddenMarker, 'ignored private message');

    const visibleMarker = `IGNORE-OTHER-RECIPIENT-${Date.now()}`;
    const observerCursor = received.get(names.observer).length;
    await runAs('paper-2', names.sender, `tell ${names.observer} ${visibleMarker}`);
    await waitFor(names.observer, observerCursor, visibleMarker, 'private message to a non-ignoring recipient');
    await assertMessageCount(names.observer, observerCursor, visibleMarker, 1,
      'private message to a non-ignoring recipient');

    const hiddenChatMarker = `IGNORE-CHAT-HIDDEN-${Date.now()}`;
    const observerChatCursor = received.get(names.observer).length;
    const viewerChatCursor = received.get(names.viewer).length;
    await runChat('paper-2', names.sender, hiddenChatMarker);
    await waitFor(names.observer, observerChatCursor, hiddenChatMarker, 'chat visible to a different recipient');
    await assertMessageCount(names.observer, observerChatCursor, hiddenChatMarker, 1,
      'network chat to a different recipient');
    await waitForSilence(names.viewer, viewerChatCursor, hiddenChatMarker, 'ignored network chat');
    assertClientsHealthy();

    console.log(`RESULT ${JSON.stringify({ phase, ignoreListed: true, ignoredPrivateHidden: true,
      otherRecipientUnaffected: true, ignoredNetworkChatHidden: true, hiddenMarker, visibleMarker,
      hiddenChatMarker })}`);
  } else {
    let cursor = received.get(names.viewer).length;
    await runAs('paper-1', names.viewer, 'lunachat ignore list');
    await waitFor(names.viewer, cursor, names.sender, 'ignore list restored after Velocity restart');

    const hiddenMarker = `IGNORE-PERSISTED-${Date.now()}`;
    const senderCursor = received.get(names.sender).length;
    const viewerCursor = received.get(names.viewer).length;
    await runAs('paper-2', names.sender, `tell ${names.viewer} ${hiddenMarker}`);
    await waitFor(names.sender, senderCursor, hiddenMarker, 'successful persisted private-message sender echo');
    await assertMessageCount(names.sender, senderCursor, hiddenMarker, 1,
      'persisted private-message sender echo');
    await waitForSilence(names.viewer, viewerCursor, hiddenMarker,
      'persisted ignore after Velocity restart');

    const hiddenChatMarker = `IGNORE-CHAT-PERSISTED-${Date.now()}`;
    const observerChatCursor = received.get(names.observer).length;
    const viewerChatCursor = received.get(names.viewer).length;
    await runChat('paper-2', names.sender, hiddenChatMarker);
    await waitFor(names.observer, observerChatCursor, hiddenChatMarker,
      'network chat after Velocity restart to a different recipient');
    await assertMessageCount(names.observer, observerChatCursor, hiddenChatMarker, 1,
      'network chat after Velocity restart to a different recipient');
    await waitForSilence(names.viewer, viewerChatCursor, hiddenChatMarker,
      'persisted ignore after Velocity restart');

    cursor = received.get(names.viewer).length;
    await runAs('paper-1', names.viewer, `lunachat unignore ${names.sender}`);
    await waitFor(names.viewer, cursor, names.sender, 'unignore command acknowledgment');
    await sleep(500);

    const visibleMarker = `IGNORE-REMOVED-${Date.now()}`;
    const viewerCursorAfterUnignore = received.get(names.viewer).length;
    await runAs('paper-2', names.sender, `tell ${names.viewer} ${visibleMarker}`);
    await waitFor(names.viewer, viewerCursorAfterUnignore, visibleMarker, 'private message after unignore');
    await assertMessageCount(names.viewer, viewerCursorAfterUnignore, visibleMarker, 1,
      'private message after unignore');

    const visibleChatMarker = `IGNORE-CHAT-REMOVED-${Date.now()}`;
    const viewerVisibleChatCursor = received.get(names.viewer).length;
    await runChat('paper-2', names.sender, visibleChatMarker);
    await waitFor(names.viewer, viewerVisibleChatCursor, visibleChatMarker,
      'network chat after unignore');
    await assertMessageCount(names.viewer, viewerVisibleChatCursor, visibleChatMarker, 1,
      'network chat after unignore');
    assertClientsHealthy();

    console.log(`RESULT ${JSON.stringify({ phase, persistedAcrossVelocityRestart: true,
      remainedHiddenUntilUnignored: true, visibleAfterUnignore: true, ignoredNetworkChatHidden: true,
      visibleNetworkChatAfterUnignore: true, hiddenMarker, visibleMarker, hiddenChatMarker,
      visibleChatMarker })}`);
  }
}

main().catch((error) => {
  console.error(`E2E_FAILURE ${error.stack || error}`);
  process.exitCode = 1;
}).finally(async () => {
  await sleep(300);
  clients.forEach((client) => {
    client._lcE2EExpectedEnd = true;
    client.end();
  });
  setTimeout(() => process.exit(), 500);
});
