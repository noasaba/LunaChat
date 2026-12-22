const mc = require('minecraft-protocol');
const fs = require('node:fs');
const path = require('node:path');

const host = process.env.MC_HOST || '127.0.0.1';
const port = Number(process.env.MC_PORT || 28665);
const version = process.env.MC_VERSION || '26.2';
const channelId = process.env.MC_E2E_CHANNEL_ID;
const externalId = `bridge-e2e-${Date.now()}`;
const marker = `BRIDGE-API-E2E-${Date.now()}`;
const testStatePath = process.env.MC_TEST_STATE;
const names = {
  publisher: process.env.MC_E2E_PUBLISHER || 'LunaBridgeA',
  observer: process.env.MC_E2E_OBSERVER || 'LunaBridgeB'
};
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

async function waitFor(username, fromIndex, needle, label, timeout = 15000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    assertClientsHealthy();
    const entries = received.get(username) || [];
    if (entries.slice(fromIndex).some((entry) => entry.raw.includes(needle))) return;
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

async function main() {
  assert(channelId, 'MC_E2E_CHANNEL_ID must be a canonical external-enabled LunaChat channel UUID');
  assert(host === '127.0.0.1' || host === 'localhost', 'refusing to connect anywhere except loopback');
  assert(port > 0 && port < 65536, 'MC_PORT must be a valid localhost port');
  if (testStatePath) {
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
  } else {
    assert(process.env.MC_E2E_ALLOW_EMPTY_LOOPBACK === '1',
      'set MC_E2E_ALLOW_EMPTY_LOOPBACK=1 only for a disposable localhost test stack');
  }
  const status = await ping();
  assert(status.players.online === 0,
    `refusing to run with existing players online (${status.players.online}); this test logs in two offline clients`);

  const publisher = await connect(names.publisher);
  await sleep(5200);
  const observer = await connect(names.observer);
  await sleep(4500);

  // Keep one carrier on each Paper edge so plugin messaging can deliver in both directions.
  observer.chat('/server paper-1');
  await sleep(2500);
  publisher.chat('/server paper-2');
  await sleep(3500);
  assertClientsHealthy();

  const publisherCursor = received.get(names.publisher).length;
  const observerCursor = received.get(names.observer).length;
  publisher.chat(`/lcbridgee2e publish ${channelId} ${externalId} ${marker}`);

  await waitFor(names.publisher, publisherCursor, 'LCBRIDGE_E2E_RESULT', 'API publish result');
  const result = (received.get(names.publisher) || []).slice(publisherCursor)
    .find((entry) => entry.raw.includes('LCBRIDGE_E2E_RESULT'));
  assert(result.raw.includes('first=ACCEPTED'), `first publish was not accepted: ${result.raw}`);
  assert(result.raw.includes('second=DUPLICATE'), `retry was not deduplicated: ${result.raw}`);
  assert(result.raw.includes('sameId=true'), `duplicate did not retain the logical message ID: ${result.raw}`);

  await waitFor(names.publisher, publisherCursor, marker, 'publisher message delivery');
  await waitFor(names.observer, observerCursor, marker, 'cross-server observer delivery');
  await assertCount(names.publisher, publisherCursor, marker, 1, 'publisher message delivery');
  await assertCount(names.observer, observerCursor, marker, 1, 'cross-server observer delivery');
  assertClientsHealthy();

  console.log(`RESULT ${JSON.stringify({ first: 'ACCEPTED', retry: 'DUPLICATE', sameLogicalId: true,
    publishedOncePerEdge: true, externalId, marker })}`);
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
