const mc = require('minecraft-protocol');

const host = process.env.MC_HOST || '127.0.0.1';
const port = Number(process.env.MC_PORT || 28577);
const version = process.env.MC_VERSION || '26.2';
const receiverName = process.env.MC_GEMINI_RECEIVER || 'LCGeminiJa26';
const senderName = process.env.MC_GEMINI_SENDER || 'LCGeminiEn26';
const source = 'The train station is two blocks east of the library.';
const clients = [];
const received = new Map();
const dirtyPreferences = new Map([
  [receiverName, new Set()],
  [senderName, new Set()]
]);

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
    client._lcUsername = username;
    client._lcConnected = false;
    client._lcExpectedEnd = false;
    client._lcFailure = null;
    const timeout = setTimeout(() => reject(new Error(`${username} login timed out`)), 25000);
    for (const kind of ['playerChat', 'systemChat', 'disguisedChat', 'chat']) {
      client.on(kind, (packet) => {
        const entry = { kind, packet, raw: JSON.stringify(packet) };
        received.get(username).push(entry);
        console.log(`CHAT ${username} ${kind} ${entry.raw}`);
      });
    }
    client.on('state', (next) => {
      if (next === mc.states.PLAY) {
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
      console.error(`CLIENT_ERROR ${username} ${error.message}`);
    });
    client.on('end', (reason) => {
      if (client._lcConnected && !client._lcExpectedEnd) {
        client._lcFailure = new Error(`connection ended unexpectedly: ${reason || 'no reason'}`);
      }
      console.log(`CLIENT_END ${username} ${reason || ''}`);
    });
  });
}

function assertClientsHealthy() {
  for (const client of clients) {
    assert(client._lcConnected, `${client._lcUsername} is not connected`);
    assert(!client._lcFailure,
      `${client._lcUsername} connection failed: ${client._lcFailure && client._lcFailure.message}`);
  }
}

async function waitFor(username, fromIndex, predicate, description, timeout = 45000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    assertClientsHealthy();
    const entries = (received.get(username) || []).slice(fromIndex);
    if (entries.some(predicate)) return entries;
    await sleep(100);
  }
  throw new Error(`${username} did not receive ${description}`);
}

async function assertCount(username, fromIndex, predicate, expected, description, settleMillis = 2000) {
  const end = Date.now() + settleMillis;
  while (Date.now() < end) {
    assertClientsHealthy();
    await sleep(100);
  }
  const actual = (received.get(username) || []).slice(fromIndex).filter(predicate).length;
  assert(actual === expected, `${description}: received ${actual} matching chat packets; expected ${expected}`);
}

async function cleanupPreferences() {
  const cleanupSteps = [
    { username: receiverName, preference: 'translation', command: '/lunachat translate off',
      confirmation: '受信翻訳をOFFにしました' },
    { username: receiverName, preference: 'locale', command: '/lunachat locale reset',
      confirmation: '翻訳先言語をMinecraftクライアント設定に戻しました' },
    { username: senderName, preference: 'locale', command: '/lunachat locale reset',
      confirmation: '翻訳先言語をMinecraftクライアント設定に戻しました' }
  ];
  for (const step of cleanupSteps) {
    if (!dirtyPreferences.get(step.username).has(step.preference)) continue;
    const client = clients.find((candidate) => candidate._lcUsername === step.username
      && candidate._lcConnected && !candidate._lcExpectedEnd && !candidate._lcFailure);
    if (!client) continue;
    const cursor = received.get(step.username).length;
    try {
      client.chat(step.command);
      await waitFor(step.username, cursor, (entry) => entry.raw.includes(step.confirmation),
        `cleanup ${step.preference}`, 4000);
      dirtyPreferences.get(step.username).delete(step.preference);
    } catch (failure) {
      console.warn(`CLEANUP_WARNING ${step.username} ${step.preference}: ${failure.message}`);
    }
  }
}

async function main() {
  assert(host === '127.0.0.1' || host === 'localhost', 'refusing to connect anywhere except loopback');
  assert(port > 0 && port < 65536, 'MC_PORT must be a valid localhost port');
  assert(process.env.MC_E2E_ALLOW_EMPTY_LOOPBACK === '1',
    'set MC_E2E_ALLOW_EMPTY_LOOPBACK=1 only for a disposable localhost test stack');
  assert(receiverName !== senderName, 'the two test usernames must differ');
  assert(mc.supportedVersions.includes(version),
    `minecraft-protocol does not support MC_VERSION=${version}; update the test client dependency first`);
  const status = await ping();
  assert(status.players.online === 0,
    `refusing to run with existing players online (${status.players.online}); this test logs in two offline clients`);
  assert(status.players.max >= 2, 'the server must have room for two test clients');

  const receiver = await connect(receiverName);
  await sleep(5200);
  const sender = await connect(senderName);
  await sleep(4500);

  receiver.chat('/server paper-1');
  sender.chat('/server paper-2');
  await sleep(5000);

  let cursor = received.get(receiverName).length;
  receiver.chat('/lunachat status');
  await waitFor(receiverName, cursor,
    (entry) => entry.raw.includes('LunaChat integration:') && entry.raw.includes('READY'),
    'READY network integration status');

  cursor = received.get(receiverName).length;
  dirtyPreferences.get(receiverName).add('translation');
  receiver.chat('/lunachat translate on');
  await waitFor(receiverName, cursor, (entry) => entry.raw.includes('受信翻訳をON'), 'translation-enable confirmation');
  cursor = received.get(receiverName).length;
  dirtyPreferences.get(receiverName).add('locale');
  receiver.chat('/lunachat locale ja');
  await waitFor(receiverName, cursor, (entry) => entry.raw.includes('翻訳先言語を ja に設定しました'), 'Japanese locale confirmation');
  cursor = received.get(senderName).length;
  dirtyPreferences.get(senderName).add('locale');
  sender.chat('/lunachat locale en');
  await waitFor(senderName, cursor, (entry) => entry.raw.includes('翻訳先言語を en に設定しました'), 'English locale confirmation');

  if (process.env.MC_E2E_FORCE_FAILURE_AFTER_PREFERENCES === '1') {
    throw new Error('intentional failpoint after changing translation preferences');
  }

  const messageCursor = received.get(receiverName).length;
  sender.chat(source);
  const japanese = /[\u3040-\u30ff\u3400-\u9fff]/;
  const translated = (entry) => entry.raw.includes(source)
    && entry.raw.includes('gray')
    && japanese.test(entry.raw);
  await waitFor(receiverName, messageCursor, translated, 'Gemini Japanese translation and gray source text');
  await assertCount(receiverName, messageCursor, translated, 1, 'Gemini translation');

  cursor = received.get(receiverName).length;
  receiver.chat('/lunachat translate off');
  await waitFor(receiverName, cursor, (entry) => entry.raw.includes('受信翻訳をOFFにしました'), 'translation preference cleanup');
  dirtyPreferences.get(receiverName).delete('translation');
  cursor = received.get(receiverName).length;
  receiver.chat('/lunachat locale reset');
  await waitFor(receiverName, cursor,
    (entry) => entry.raw.includes('翻訳先言語をMinecraftクライアント設定に戻しました'), 'receiver locale cleanup');
  dirtyPreferences.get(receiverName).delete('locale');
  cursor = received.get(senderName).length;
  sender.chat('/lunachat locale reset');
  await waitFor(senderName, cursor,
    (entry) => entry.raw.includes('翻訳先言語をMinecraftクライアント設定に戻しました'), 'sender locale cleanup');
  dirtyPreferences.get(senderName).delete('locale');

  assertClientsHealthy();
  console.log(`RESULT ${JSON.stringify({ translatedOnce: true, originalShownInGray: true,
    provider: 'Gemini', model: process.env.MC_GEMINI_MODEL || 'configured on Paper' })}`);
}

main().catch((error) => {
  console.error(`E2E_FAILURE ${error.stack || error}`);
  process.exitCode = 1;
}).finally(async () => {
  await cleanupPreferences();
  await sleep(250);
  clients.forEach((client) => {
    client._lcExpectedEnd = true;
    client.end();
  });
  setTimeout(() => process.exit(), 500);
});
