// The temporary mctest stack uses Minecraft 26.2 while Prismarine's data
// currently only ships the 26.1 chat packet schema. Keep this compatibility
// shim scoped to the synthetic test client and remove it once native support
// is available.
const originalMinecraftData = require('minecraft-data');
const version = process.env.MC_VERSION || '26.2';
if (version === '26.2' && !originalMinecraftData('26.2')) {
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
  const patchedMinecraftData = (requested) => requested === '26.2' || requested === 776
    ? data262
    : originalMinecraftData(requested);
  Object.assign(patchedMinecraftData, originalMinecraftData, { versionsByMinecraftVersion });
  require.cache[require.resolve('minecraft-data')].exports = patchedMinecraftData;
}

const mc = require('minecraft-protocol');

const host = process.env.MC_HOST || '127.0.0.1';
const port = Number(process.env.MC_PORT || 28577);
const receiverName = process.env.MC_TRANSLATION_RECEIVER || 'LCProbeJa26';
const senderName = process.env.MC_TRANSLATION_SENDER || 'LCProbeEn26';
const url = 'https://example.org/?x=1&a=2&b=3#abc';
// Keep enough English prose after URL stripping for the conservative local
// detector to classify the message without treating the URL itself as text.
const urlPhrase = `Visit this ${url}`;
const clients = [];
const received = new Map();
const dirtyPreferences = new Map([
  [receiverName, new Set()],
  [senderName, new Set()]
]);
const dirtyPhrases = [];

if (!mc.supportedVersions.includes(version)) {
  assert(version === '26.2' && mc.supportedVersions.includes('26.1'),
    `minecraft-protocol does not support MC_VERSION=${version}`);
  mc.supportedVersions.push('26.2');
}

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

async function waitFor(username, fromIndex, predicate, description, timeout = 12000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    assertClientsHealthy();
    const entries = (received.get(username) || []).slice(fromIndex);
    if (entries.some(predicate)) return entries;
    await sleep(100);
  }
  throw new Error(`${username} did not receive ${description}`);
}

async function assertCount(username, fromIndex, predicate, expected, description, settleMillis = 1500) {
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

async function cleanupPhrases() {
  const sender = clients.find((candidate) => candidate._lcUsername === senderName
    && candidate._lcConnected && !candidate._lcExpectedEnd && !candidate._lcFailure);
  if (!sender) return;
  for (const phrase of dirtyPhrases) {
    const cursor = received.get(senderName).length;
    sender.chat(`/lunachat translation phrase remove ${phrase.source} ${phrase.target} ${phrase.text}`);
    try {
      await waitFor(senderName, cursor,
        (entry) => entry.raw.includes('定型訳を削除しました') || entry.raw.includes('一致する定型訳がありません'),
        'phrase cleanup', 5000);
    } catch (failure) {
      console.warn(`CLEANUP_WARNING phrase: ${failure.message}`);
    }
  }
}

function collectOpenUrls(value, urls = []) {
  if (typeof value === 'string') {
    const trimmed = value.trim();
    if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
      try { collectOpenUrls(JSON.parse(trimmed), urls); } catch (_) { /* regular chat text */ }
    }
    return urls;
  }
  if (Array.isArray(value)) {
    value.forEach((child) => collectOpenUrls(child, urls));
    return urls;
  }
  if (value && typeof value === 'object') {
    const click = value.clickEvent || value.click_event;
    if (click && String(click.action).toLowerCase() === 'open_url') urls.push(click.url || click.value);
    Object.values(value).forEach((child) => collectOpenUrls(child, urls));
  }
  return urls;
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
  // Paper's same-address connection throttle rejects offline clients that join too close together.
  await sleep(5200);
  const sender = await connect(senderName);
  await sleep(4500);

  receiver.chat('/server paper-1');
  sender.chat('/server paper-2');
  await sleep(5000);

  let cursor = received.get(receiverName).length;
  receiver.chat('/lunachat status');
  const statusEntries = await waitFor(receiverName, cursor,
    (entry) => entry.raw.includes('LunaChat integration:'), 'network integration status');
  const networkStatus = statusEntries.find((entry) => entry.raw.includes('LunaChat integration:'));
  assert(networkStatus.raw.includes('READY'), `Paper network edge is not READY: ${networkStatus.raw}`);

  cursor = received.get(receiverName).length;
  dirtyPreferences.get(receiverName).add('translation');
  receiver.chat('/lunachat translate on');
  await waitFor(receiverName, cursor, (entry) => entry.raw.includes('受信翻訳をON'), 'translation-enable confirmation');
  cursor = received.get(receiverName).length;
  dirtyPreferences.get(receiverName).add('locale');
  receiver.chat('/lunachat locale ja');
  await waitFor(receiverName, cursor,
    (entry) => entry.raw.includes('翻訳先言語を ja に設定しました'),
    'Japanese locale confirmation');
  cursor = received.get(senderName).length;
  dirtyPreferences.get(senderName).add('locale');
  // Intentionally disagree with the first message's English text: source
  // detection must be per-message, while this saved locale remains the
  // sender's receive-language preference/fallback.
  sender.chat('/lunachat locale ja');
  await waitFor(senderName, cursor,
    (entry) => entry.raw.includes('翻訳先言語を ja に設定しました'),
    'Japanese sender locale confirmation');

  for (const phrase of [
    { source: 'en', target: 'ja', text: 'hello', translation: 'こんにちは' },
    { source: 'ja', target: 'en', text: 'こんにちは', translation: 'hello' },
    { source: 'en', target: 'ja', text: urlPhrase, translation: `こちら ${url}` }
  ]) {
    const commandCursor = received.get(senderName).length;
    dirtyPhrases.push(phrase);
    sender.chat(`/lunachat translation phrase add ${phrase.source} ${phrase.target} ${phrase.text} -- ${phrase.translation}`);
    await waitFor(senderName, commandCursor,
      (entry) => entry.raw.includes('定型訳を登録しました'), `shared phrase registration (${phrase.text})`);
  }

  if (process.env.MC_E2E_FORCE_FAILURE_AFTER_PREFERENCES === '1') {
    throw new Error('intentional failpoint after changing translation preferences');
  }

  const helloCursor = received.get(receiverName).length;
  const senderHelloCursor = received.get(senderName).length;
  sender.chat('hello');
  const translatedHello = (entry) => entry.raw.includes('こんにちは')
    && entry.raw.includes('hello') && entry.raw.includes('gray');
  await waitFor(receiverName, helloCursor, translatedHello, 'translated hello with gray original');
  await assertCount(receiverName, helloCursor, translatedHello, 1, 'translated hello');
  await waitFor(senderName, senderHelloCursor, (entry) => entry.raw.includes('hello'), 'sender hello echo');
  await assertCount(senderName, senderHelloCursor, (entry) => entry.raw.includes('hello'), 1, 'sender hello echo');

  // Change only the receiver's target and source text. The sender still has a
  // saved Japanese locale, but this Japanese message must be detected as ja
  // and translated to English; detection must not latch onto the last result.
  cursor = received.get(receiverName).length;
  dirtyPreferences.get(receiverName).add('locale');
  receiver.chat('/lunachat locale en');
  await waitFor(receiverName, cursor,
    (entry) => entry.raw.includes('翻訳先言語を en に設定しました'), 'English receiver locale');
  const japaneseCursor = received.get(receiverName).length;
  const senderJapaneseCursor = received.get(senderName).length;
  sender.chat('こんにちは');
  const translatedJapanese = (entry) => entry.raw.includes('hello')
    && entry.raw.includes('こんにちは') && entry.raw.includes('gray');
  await waitFor(receiverName, japaneseCursor, translatedJapanese,
    'Japanese source detected and translated to English');
  await assertCount(receiverName, japaneseCursor, translatedJapanese, 1,
    'Japanese-source translation');
  await waitFor(senderName, senderJapaneseCursor, (entry) => entry.raw.includes('こんにちは'),
    'Japanese sender echo');
  await assertCount(senderName, senderJapaneseCursor,
    (entry) => entry.raw.includes('こんにちは'), 1, 'Japanese sender echo');

  // Exercise the same per-message source resolution on the cross-backend tell path.
  cursor = received.get(receiverName).length;
  receiver.chat('/lunachat locale ja');
  await waitFor(receiverName, cursor,
    (entry) => entry.raw.includes('翻訳先言語を ja に設定しました'), 'Japanese tell receiver locale');
  const tellCursor = received.get(receiverName).length;
  sender.chat(`/tell ${receiverName} hello`);
  const translatedTell = (entry) => entry.raw.includes('こんにちは')
    && entry.raw.includes('hello') && entry.raw.includes('gray');
  await waitFor(receiverName, tellCursor, translatedTell,
    'English tell detected despite sender Japanese locale');
  await assertCount(receiverName, tellCursor, translatedTell, 1, 'translated tell');

  const fallback = `LC-FALLBACK-${Date.now()}`;
  const fallbackCursor = received.get(receiverName).length;
  sender.chat(fallback);
  await waitFor(receiverName, fallbackCursor, (entry) => entry.raw.includes(fallback), 'unmapped fallback');
  await assertCount(receiverName, fallbackCursor, (entry) => entry.raw.includes(fallback), 1, 'unmapped fallback');

  const urlCursor = received.get(receiverName).length;
  sender.chat(urlPhrase);
  const urlEntries = await waitFor(receiverName, urlCursor,
    (entry) => entry.raw.includes('こちら') && entry.raw.includes(url), 'translated URL phrase');
  await assertCount(receiverName, urlCursor,
    (entry) => entry.raw.includes('こちら') && entry.raw.includes(url), 1, 'translated URL phrase');
  const deliveredUrlEntry = urlEntries.find((entry) => entry.raw.includes('こちら') && entry.raw.includes(url));
  const links = collectOpenUrls(deliveredUrlEntry.packet);
  assert(links.length === 2, `expected translated and original URLs to be clickable exactly once each; got ${links.length}`);
  assert(links.every((target) => target === url), `URL click targets include a broken/extended URL: ${JSON.stringify(links)}`);

  cursor = received.get(receiverName).length;
  receiver.chat('/lunachat translate off');
  await waitFor(receiverName, cursor,
    (entry) => entry.raw.includes('受信翻訳をOFFにしました'), 'receiver preference cleanup');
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
  console.log(`RESULT ${JSON.stringify({ translatedOnce: true, fallbackOnce: true,
    urlMessageOnce: true, exactUrlClickTargets: links, provider: 'phrase-map (no API key required)' })}`);
}

main().catch((error) => {
  console.error(`E2E_FAILURE ${error.stack || error}`);
  process.exitCode = 1;
}).finally(async () => {
  await cleanupPhrases();
  await cleanupPreferences();
  await sleep(250);
  clients.forEach((client) => {
    client._lcExpectedEnd = true;
    client.end();
  });
  setTimeout(() => process.exit(), 500);
});
