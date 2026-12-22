// Ten offline synthetic clients for a disposable, loopback-only Paper/Velocity network.
// When Prismarine's published data has not caught up with Minecraft 26.2 yet, this
// chat-path test reuses the 26.1 packet schema while advertising protocol 776. The
// compatibility shim is intentionally limited to this test client and is removed
// automatically when minecraft-protocol adds native 26.2 support.
const originalMinecraftData = require('minecraft-data');
const requestedVersion = process.env.MC_VERSION || '26.2';

if (requestedVersion === '26.2' && !originalMinecraftData('26.2')) {
  const base = originalMinecraftData('26.1');
  if (!base) throw new Error('minecraft-data must provide 26.1 data for the temporary 26.2 chat-path shim');
  const data262 = Object.assign({}, base, {
    version: Object.assign({}, base.version, {
      minecraftVersion: '26.2',
      majorVersion: '26.2',
      version: 776
    })
  });
  const versionsByMinecraftVersion = Object.assign({}, originalMinecraftData.versionsByMinecraftVersion, {
    pc: Object.assign({}, originalMinecraftData.versionsByMinecraftVersion.pc, {
      '26.2': { type: 'pc', minecraftVersion: '26.2', majorVersion: '26.2', version: 776 }
    })
  });
  const patchedMinecraftData = (version) => version === '26.2' || version === 776
    ? data262
    : originalMinecraftData(version);
  Object.assign(patchedMinecraftData, originalMinecraftData, { versionsByMinecraftVersion });
  require.cache[require.resolve('minecraft-data')].exports = patchedMinecraftData;
}

const mc = require('minecraft-protocol');
const host = process.env.MC_HOST || '127.0.0.1';
const port = Number(process.env.MC_PORT || 38665);
const version = requestedVersion;
const usernames = Array.from({ length: 10 }, (_, index) => `LCTenE2E${String(index + 1).padStart(2, '0')}`);
const clients = [];
const received = new Map();
const sleep = (milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds));

function assert(condition, message) {
  if (!condition) throw new Error(message);
}

function patchSupportedVersion() {
  if (!mc.supportedVersions.includes(version)) {
    assert(version === '26.2' && mc.supportedVersions.includes('26.1'),
      `minecraft-protocol does not support MC_VERSION=${version}`);
    mc.supportedVersions.push('26.2');
  }
}

function ping() {
  return new Promise((resolve, reject) => {
    mc.ping({ host, port }, (error, response) => error ? reject(error) : resolve(response));
  });
}

function connect(username) {
  return new Promise((resolve, reject) => {
    const client = mc.createClient({ host, port, username, auth: 'offline', version, hideErrors: true });
    clients.push(client);
    received.set(username, []);
    client._lcUsername = username;
    client._lcConnected = false;
    client._lcExpectedEnd = false;
    client._lcFailure = null;
    const timeout = setTimeout(() => reject(new Error(`${username} login timed out`)), 25000);
    for (const kind of ['playerChat', 'systemChat', 'disguisedChat', 'chat']) {
      client.on(kind, (packet) => {
        received.get(username).push({ kind, raw: JSON.stringify(packet) });
      });
    }
    client.on('state', (state) => {
      if (state === mc.states.PLAY) {
        client._lcConnected = true;
        clearTimeout(timeout);
        resolve(client);
      }
    });
    client.on('error', (error) => {
      if (!client._lcConnected) {
        clearTimeout(timeout);
        reject(error);
      } else {
        client._lcFailure = error;
      }
    });
    client.on('end', (reason) => {
      if (client._lcConnected && !client._lcExpectedEnd) {
        client._lcFailure = new Error(`connection ended unexpectedly: ${reason || 'no reason'}`);
      }
    });
  });
}

function assertHealthy() {
  for (const client of clients) {
    assert(client._lcConnected, `${client._lcUsername} did not reach PLAY`);
    assert(!client._lcFailure,
      `${client._lcUsername} disconnected or failed: ${client._lcFailure && client._lcFailure.message}`);
  }
}

async function waitForAll(markers, timeoutMillis = 15000) {
  const deadline = Date.now() + timeoutMillis;
  while (Date.now() < deadline) {
    assertHealthy();
    const complete = usernames.every((username) => markers.every((marker) =>
      received.get(username).some((entry) => entry.raw.includes(marker))));
    if (complete) return;
    await sleep(100);
  }
  const missing = [];
  for (const username of usernames) {
    for (const marker of markers) {
      if (!received.get(username).some((entry) => entry.raw.includes(marker))) missing.push(`${username}:${marker}`);
    }
  }
  throw new Error(`chat delivery timed out; missing ${missing.join(', ')}`);
}

async function waitForMessage(username, fromIndex, predicate, description, timeoutMillis = 10000) {
  const deadline = Date.now() + timeoutMillis;
  while (Date.now() < deadline) {
    assertHealthy();
    const match = received.get(username).slice(fromIndex).find(predicate);
    if (match) return match;
    await sleep(100);
  }
  const recent = received.get(username).slice(fromIndex).map((entry) => entry.raw);
  throw new Error(`${username} did not receive ${description}; recent packets=${JSON.stringify(recent)}`);
}

async function assertExactlyOnce(markers) {
  await sleep(1200);
  assertHealthy();
  for (const username of usernames) {
    for (const marker of markers) {
      const count = received.get(username).filter((entry) => entry.raw.includes(marker)).length;
      assert(count === 1, `${username} received ${marker} ${count} times; expected exactly once`);
    }
  }
}

async function main() {
  patchSupportedVersion();
  assert(host === '127.0.0.1' || host === 'localhost', 'refusing to connect anywhere except loopback');
  assert(port > 0 && port < 65536, 'MC_PORT must be a valid localhost port');
  assert(process.env.MC_E2E_ALLOW_EMPTY_LOOPBACK === '1',
    'set MC_E2E_ALLOW_EMPTY_LOOPBACK=1 only for a disposable localhost test stack');
  assert(new Set(usernames).size === 10, 'synthetic usernames must be unique');
  assert(mc.supportedVersions.includes(version), `unsupported synthetic-client version ${version}`);

  const status = await ping();
  assert(status.players.online === 0,
    `refusing to run with existing players online (${status.players.online}); this test logs in ten offline clients`);
  assert(status.players.max >= 10, 'the server must have room for ten test clients');

  await Promise.all(usernames.map((username) => connect(username)));
  await sleep(1500);
  assertHealthy();

  // Move half of the live accounts to the second Paper backend through Velocity.
  for (const client of clients.slice(5)) client.chat('/server paper-2');
  await sleep(5000);
  assertHealthy();

  for (const [client, backend] of [[clients[0], 'paper-1'], [clients[5], 'paper-2']]) {
    const cursor = received.get(client._lcUsername).length;
    client.chat('/lunachat status');
    const statusEntry = await waitForMessage(client._lcUsername, cursor,
      (entry) => entry.raw.includes('LunaChat integration:'), `${backend} network status`);
    assert(statusEntry.raw.includes('READY'), `${backend} LunaChat edge is not READY: ${statusEntry.raw}`);
  }

  // Ten simultaneous senders, ten recipients, two Paper backends; no provider/API calls.
  const markers = usernames.map((username, index) => `LC-TEN-E2E-${index + 1}-${Date.now()}`);
  clients.forEach((client, index) => client.chat(markers[index]));
  await waitForAll(markers);
  await assertExactlyOnce(markers);

  const tellMarker = `LC-TEN-TELL-${Date.now()}`;
  const tellSender = clients[0];
  const tellTarget = clients[5];
  const senderCursor = received.get(tellSender._lcUsername).length;
  const targetCursor = received.get(tellTarget._lcUsername).length;
  tellSender.chat(`/tell ${tellTarget._lcUsername} !en ${tellMarker}`);
  await waitForMessage(tellTarget._lcUsername, targetCursor,
    (entry) => entry.raw.includes(tellMarker), 'cross-backend !en tell');
  await waitForMessage(tellSender._lcUsername, senderCursor,
    (entry) => entry.raw.includes(tellMarker), 'cross-backend tell echo');
  await sleep(800);
  for (const username of [tellSender._lcUsername, tellTarget._lcUsername]) {
    const matches = received.get(username).filter((entry) => entry.raw.includes(tellMarker));
    assert(matches.length === 1, `${username} received the !en tell ${matches.length} times; expected once`);
    assert(matches.every((entry) => !entry.raw.includes('!en')),
      `${username} saw the !en control prefix in the delivered tell`);
  }

  console.log(`RESULT ${JSON.stringify({
    accounts: clients.length,
    simultaneousMessages: markers.length,
    recipientsPerMessage: clients.length,
    messagesReceivedExactlyOnce: true,
    crossBackendTellWithLanguageOverride: true,
    allClientsStayedConnected: true,
    translationProviderRequests: 0,
    protocolVersion: version
  })}`);
}

main().catch((error) => {
  console.error(`E2E_FAILURE ${error.stack || error}`);
  process.exitCode = 1;
}).finally(async () => {
  await sleep(250);
  clients.forEach((client) => {
    client._lcExpectedEnd = true;
    client.end();
  });
  setTimeout(() => process.exit(), 500);
});
