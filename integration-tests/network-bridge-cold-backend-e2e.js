const mc = require('minecraft-protocol');
const fs = require('node:fs');
const path = require('node:path');

const host = process.env.MC_HOST || '127.0.0.1';
const port = Number(process.env.MC_PORT || 28665);
const version = process.env.MC_VERSION || '26.2';
const channelId = process.env.MC_E2E_CHANNEL_ID;
const testStatePath = process.env.MC_TEST_STATE;
const publisherName = process.env.MC_E2E_PUBLISHER || 'LCColdPublisher';
const observerName = process.env.MC_E2E_OBSERVER || 'LCColdObserver';
const externalId = `bridge-cold-e2e-${Date.now()}`;
const marker = `BRIDGE-COLD-E2E-${Date.now()}`;
const clients = [];
const received = new Map();

const sleep = (milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds));

function assert(condition, message) {
  if (!condition) throw new Error(message);
}

function ping() {
  return new Promise((resolve, reject) => {
    mc.ping({ host, port }, (error, response) => error ? reject(error) : resolve(response));
  });
}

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
    for (const kind of ['playerChat', 'systemChat', 'disguisedChat', 'chat']) {
      client.on(kind, (packet) => {
        const raw = JSON.stringify(packet);
        received.get(username).push({ kind, raw });
        console.log(`CHAT ${username} ${kind} ${raw}`);
      });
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

function assertClientsHealthy() {
  for (const client of clients) {
    assert(client._lcE2EConnected, `${client._lcE2EUsername} is not connected`);
    assert(!client._lcE2EFailure,
      `${client._lcE2EUsername} connection failed: ${client._lcE2EFailure && client._lcE2EFailure.message}`);
  }
}

async function waitFor(username, fromIndex, needle, label, timeout = 20000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    assertClientsHealthy();
    if ((received.get(username) || []).slice(fromIndex).some((entry) => entry.raw.includes(needle))) return;
    await sleep(100);
  }
  throw new Error(`${label}: ${username} did not receive ${needle}`);
}

async function assertCount(username, fromIndex, needle, expected, label, settleMillis = 1800) {
  const end = Date.now() + settleMillis;
  while (Date.now() < end) {
    assertClientsHealthy();
    await sleep(100);
  }
  const actual = (received.get(username) || []).slice(fromIndex)
    .filter((entry) => entry.raw.includes(needle)).length;
  assert(actual === expected, `${label}: ${username} received ${actual}; expected ${expected}`);
}

async function waitForReady(username, label, timeout = 30000) {
  const end = Date.now() + timeout;
  let lastStatus = 'no status response';
  while (Date.now() < end) {
    assertClientsHealthy();
    const fromIndex = received.get(username).length;
    const client = clients.find((candidate) => candidate._lcE2EUsername === username
      && candidate._lcE2EConnected && !candidate._lcE2EExpectedEnd);
    assert(client, `${label}: no active client for ${username}`);
    client.chat('/lunachat status');
    try {
      await waitFor(username, fromIndex, 'LunaChat integration:', label, 2500);
    } catch (timeoutError) {
      lastStatus = 'no status response';
      await sleep(500);
      continue;
    }
    const response = received.get(username).slice(fromIndex)
      .find((entry) => entry.raw.includes('LunaChat integration:'));
    lastStatus = response.raw;
    if (lastStatus.includes('READY (AUTHORITY_MEMBERSHIP_SYNCHRONIZED)')) return;
    await sleep(1000);
  }
  throw new Error(`${label}: ${username} did not become ready; last status: ${lastStatus}`);
}

async function main() {
  assert(/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(channelId || ''),
    'MC_E2E_CHANNEL_ID must be a canonical external-enabled LunaChat channel UUID');
  assert(host === '127.0.0.1' || host === 'localhost', 'refusing to connect anywhere except loopback');
  assert(port > 0 && port < 65536, 'MC_PORT must be a valid localhost port');
  assert(publisherName !== observerName, 'the two test usernames must differ');
  assert(testStatePath, 'MC_TEST_STATE must identify the isolated mctest stack');
  const testState = JSON.parse(fs.readFileSync(testStatePath, 'utf8'));
  assert(testState.bind === '127.0.0.1', 'refusing to run unless the mctest stack binds only to loopback');
  assert(Number(testState.velocity_port) === port, 'MC_PORT must match the mctest Velocity port');
  assert(String(testState.minecraft) === version, 'MC_VERSION must match the mctest Minecraft version');
  assert(Array.isArray(testState.servers)
    && ['paper-1', 'paper-2'].every((name) => testState.servers.some((server) => server.name === name)),
  'mctest state must contain both paper-1 and paper-2');
  assert(path.basename(testStatePath) === 'state.json'
    && path.basename(path.dirname(testStatePath)) === '.mctest',
  'MC_TEST_STATE must be the state file from an isolated mctest stack');

  const status = await ping();
  assert(status.players.online === 0,
    `refusing to run with existing players online (${status.players.online}); this test connects synthetic users`);
  assert(status.players.max >= 2, 'the server must have room for two test clients');

  const publisher = await connect(publisherName);
  await waitForReady(publisherName, 'publisher Paper catalog handshake');

  const publisherCursor = received.get(publisherName).length;
  publisher.chat(`/lcbridgee2e publish ${channelId} ${externalId} ${marker}`);
  await waitFor(publisherName, publisherCursor, 'LCBRIDGE_E2E_RESULT', 'external API publish result');
  const result = (received.get(publisherName) || []).slice(publisherCursor)
    .find((entry) => entry.raw.includes('LCBRIDGE_E2E_RESULT'));
  assert(result.raw.includes('first=ACCEPTED'), `first publish was not accepted: ${result.raw}`);
  assert(result.raw.includes('second=DUPLICATE'), `retry was not deduplicated: ${result.raw}`);
  assert(result.raw.includes('sameId=true'), `duplicate did not retain its logical ID: ${result.raw}`);
  await waitFor(publisherName, publisherCursor, marker, 'publisher delivery');
  await assertCount(publisherName, publisherCursor, marker, 1, 'publisher delivery');

  // No observer has connected yet, so Paper-2 has no player plugin-message carrier.
  // Connecting it after acceptance verifies that the bounded outbox survived the cold session.
  await sleep(5200);
  await connect(observerName);
  await waitForReady(observerName, 'observer Paper-1 catalog handshake');
  const observerMoveCursor = received.get(observerName).length;
  clients.find((client) => client._lcE2EUsername === observerName).chat('/server paper-2');
  await waitForReady(observerName, 'cold Paper-2 catalog handshake');
  await waitFor(observerName, observerMoveCursor, marker, 'queued cold-backend delivery');
  await assertCount(observerName, observerMoveCursor, marker, 1, 'queued cold-backend delivery');
  await assertCount(publisherName, publisherCursor, marker, 1, 'no duplicate publisher delivery', 1000);

  console.log(`RESULT ${JSON.stringify({ accepted: 'ACCEPTED', duplicate: 'DUPLICATE',
    queuedUntilColdBackendSync: true, publishedOncePerEdge: true, externalId, marker })}`);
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
