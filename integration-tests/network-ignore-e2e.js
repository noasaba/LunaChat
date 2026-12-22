const mc = require('minecraft-protocol');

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

function runAs(player, command) {
  const client = clients.find((candidate) => candidate._lcE2EUsername === player);
  assert(client && client._lcE2EConnected && !client._lcE2EFailure,
    `player command sender is not connected: ${player}`);
  client.chat(`/${command}`);
}

function runChat(player, message) {
  const client = clients.find((candidate) => candidate._lcE2EUsername === player);
  assert(client && client._lcE2EConnected && !client._lcE2EFailure,
    `chat sender is not connected: ${player}`);
  client.chat(message);
}

async function main() {
  if (!['before-restart', 'after-restart'].includes(phase)) {
    throw new Error('phase must be before-restart or after-restart');
  }
  assert(host === '127.0.0.1' || host === 'localhost', 'refusing to connect anywhere except loopback');
  assert(port > 0 && port < 65536, 'MC_PORT must be a valid localhost port');
  assert(process.env.MC_E2E_ALLOW_EMPTY_LOOPBACK === '1',
    'set MC_E2E_ALLOW_EMPTY_LOOPBACK=1 only for a disposable localhost test stack');
  assert(new Set(Object.values(names)).size === 3, 'the three test usernames must differ');
  const status = await new Promise((resolve, reject) => {
    mc.ping({ host, port }, (error, response) => error ? reject(error) : resolve(response));
  });
  assert(status.players.online === 0,
    `refusing to run with existing players online (${status.players.online}); this test logs in three offline clients`);
  assert(status.players.max >= 3, 'the server must have room for three test clients');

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
    runAs(names.viewer, `lunachat ignore ${names.sender}`);
    await waitFor(names.viewer, cursor, names.sender, 'ignore command acknowledgment');
    await sleep(500);

    cursor = received.get(names.viewer).length;
    runAs(names.viewer, 'lunachat ignore list');
    await waitFor(names.viewer, cursor, names.sender, 'ignore list');

    const hiddenMarker = `IGNORE-HIDDEN-${Date.now()}`;
    const senderCursor = received.get(names.sender).length;
    const viewerCursor = received.get(names.viewer).length;
    runAs(names.sender, `tell ${names.viewer} ${hiddenMarker}`);
    await waitFor(names.sender, senderCursor, hiddenMarker, 'successful private-message sender echo');
    await assertMessageCount(names.sender, senderCursor, hiddenMarker, 1, 'private-message sender echo');
    await waitForSilence(names.viewer, viewerCursor, hiddenMarker, 'ignored private message');

    const visibleMarker = `IGNORE-OTHER-RECIPIENT-${Date.now()}`;
    const observerCursor = received.get(names.observer).length;
    runAs(names.sender, `tell ${names.observer} ${visibleMarker}`);
    await waitFor(names.observer, observerCursor, visibleMarker, 'private message to a non-ignoring recipient');
    await assertMessageCount(names.observer, observerCursor, visibleMarker, 1,
      'private message to a non-ignoring recipient');

    const hiddenChatMarker = `IGNORE-CHAT-HIDDEN-${Date.now()}`;
    const observerChatCursor = received.get(names.observer).length;
    const viewerChatCursor = received.get(names.viewer).length;
    runChat(names.sender, hiddenChatMarker);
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
    runAs(names.viewer, 'lunachat ignore list');
    await waitFor(names.viewer, cursor, names.sender, 'ignore list restored after Velocity restart');

    const hiddenMarker = `IGNORE-PERSISTED-${Date.now()}`;
    const senderCursor = received.get(names.sender).length;
    const viewerCursor = received.get(names.viewer).length;
    runAs(names.sender, `tell ${names.viewer} ${hiddenMarker}`);
    await waitFor(names.sender, senderCursor, hiddenMarker, 'successful persisted private-message sender echo');
    await assertMessageCount(names.sender, senderCursor, hiddenMarker, 1,
      'persisted private-message sender echo');
    await waitForSilence(names.viewer, viewerCursor, hiddenMarker,
      'persisted ignore after Velocity restart');

    const hiddenChatMarker = `IGNORE-CHAT-PERSISTED-${Date.now()}`;
    const observerChatCursor = received.get(names.observer).length;
    const viewerChatCursor = received.get(names.viewer).length;
    runChat(names.sender, hiddenChatMarker);
    await waitFor(names.observer, observerChatCursor, hiddenChatMarker,
      'network chat after Velocity restart to a different recipient');
    await assertMessageCount(names.observer, observerChatCursor, hiddenChatMarker, 1,
      'network chat after Velocity restart to a different recipient');
    await waitForSilence(names.viewer, viewerChatCursor, hiddenChatMarker,
      'persisted ignore after Velocity restart');

    cursor = received.get(names.viewer).length;
    runAs(names.viewer, `lunachat unignore ${names.sender}`);
    await waitFor(names.viewer, cursor, names.sender, 'unignore command acknowledgment');
    await sleep(500);

    const visibleMarker = `IGNORE-REMOVED-${Date.now()}`;
    const viewerCursorAfterUnignore = received.get(names.viewer).length;
    runAs(names.sender, `tell ${names.viewer} ${visibleMarker}`);
    await waitFor(names.viewer, viewerCursorAfterUnignore, visibleMarker, 'private message after unignore');
    await assertMessageCount(names.viewer, viewerCursorAfterUnignore, visibleMarker, 1,
      'private message after unignore');

    const visibleChatMarker = `IGNORE-CHAT-REMOVED-${Date.now()}`;
    const viewerVisibleChatCursor = received.get(names.viewer).length;
    runChat(names.sender, visibleChatMarker);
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
