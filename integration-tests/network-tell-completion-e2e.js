const mc = require('minecraft-protocol');

const host = process.env.MC_HOST || '127.0.0.1';
const port = Number(process.env.MC_PORT || 28665);
const version = process.env.MC_VERSION || '26.2';
const suffix = Date.now().toString(36).slice(-6).toUpperCase();
const senderName = process.env.MC_TELL_SENDER || `LCTellA${suffix}`;
const targetName = process.env.MC_TELL_TARGET || `LCTellB${suffix}`;
const offlineName = process.env.MC_TELL_OFFLINE || `LCGhost${suffix}`;
const clients = [];
let transactionId = 100;

const sleep = (milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds));

function assert(condition, message) {
  if (!condition) throw new Error(message);
}

function connect(username) {
  return new Promise((resolve, reject) => {
    const client = mc.createClient({ host, port, username, auth: 'offline', version });
    clients.push(client);
    client._lcE2EUsername = username;
    client._lcE2EConnected = false;
    client._lcE2EExpectedEnd = false;
    client._lcE2EFailure = null;
    const timeout = setTimeout(() => reject(new Error(`${username} login timed out`)), 25000);
    client.on('state', (next) => {
      if (next === mc.states.PLAY) {
        client._lcE2EConnected = true;
        clearTimeout(timeout);
        resolve(client);
      }
    });
    client.on('packet', (packet, metadata) => {
      if (process.env.MC_TELL_TRACE === '1'
          && ['tab_complete', 'system_chat', 'player_chat'].includes(metadata.name)) {
        console.log(`PACKET_IN ${username} ${metadata.name} ${JSON.stringify(packet)}`);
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

function assertHealthy(client) {
  assert(client._lcE2EConnected, `${client._lcE2EUsername} is not connected`);
  assert(!client._lcE2EFailure,
    `${client._lcE2EUsername} connection failed: ${client._lcE2EFailure && client._lcE2EFailure.message}`);
}

function disconnect(client) {
  client._lcE2EExpectedEnd = true;
  if (!client.socket || client.socket.destroyed) return Promise.resolve();
  return new Promise((resolve) => {
    const timeout = setTimeout(resolve, 3000);
    client.once('end', () => {
      clearTimeout(timeout);
      resolve();
    });
    client.end();
  });
}

function suggestions(client, command, prefix, timeoutMillis = 10000) {
  assertHealthy(client);
  const id = transactionId++;
  const text = `/${command} ${prefix}`;
  return new Promise((resolve, reject) => {
    const timeout = setTimeout(() => {
      client.removeListener('tab_complete', onResponse);
      reject(new Error(`tab completion timed out for ${text}`));
    }, timeoutMillis);
    const onResponse = (packet) => {
      if (process.env.MC_TELL_TRACE === '1') {
        console.log(`TAB_RESPONSE ${client._lcE2EUsername} expected=${id} got=${JSON.stringify(packet)}`);
      }
      if (packet.transactionId !== id) return;
      clearTimeout(timeout);
      client.removeListener('tab_complete', onResponse);
      resolve((packet.matches || []).map((entry) => entry.match));
    };
    client.on('tab_complete', onResponse);
    if (process.env.MC_TELL_TRACE === '1') console.log(`TAB_REQUEST ${client._lcE2EUsername} ${JSON.stringify({ transactionId: id, text })}`);
    client.write('tab_complete', { transactionId: id, text });
    // Modern protocol clients close the packet batch for this tick explicitly.
    client.write('tick_end', {});
  });
}

async function suggestionsOrEmpty(client, command, prefix, timeoutMillis = 3000) {
  try {
    return await suggestions(client, command, prefix, timeoutMillis);
  } catch (error) {
    if (error.message.startsWith('tab completion timed out for ')) return [];
    throw error;
  }
}

async function main() {
  assert(host === '127.0.0.1' || host === 'localhost', 'refusing to connect anywhere except loopback');
  assert(port > 0 && port < 65536, 'MC_PORT must be a valid localhost port');
  assert(process.env.MC_E2E_ALLOW_EMPTY_LOOPBACK === '1',
    'set MC_E2E_ALLOW_EMPTY_LOOPBACK=1 only for a disposable localhost test stack');
  assert(new Set([senderName, targetName, offlineName]).size === 3, 'test usernames must differ');
  for (const name of [senderName, targetName, offlineName]) {
    assert(name.length >= 3 && name.length <= 16, `test username length must be 3-16: ${name}`);
    assert(/^[A-Za-z0-9_]+$/.test(name), `test username contains unsupported characters: ${name}`);
  }

  const status = await new Promise((resolve, reject) => {
    mc.ping({ host, port }, (error, response) => error ? reject(error) : resolve(response));
  });
  assert(status.players.online === 0,
    `refusing to run with existing players online (${status.players.online}); this test logs in two offline clients`);
  assert(status.players.max >= 3, 'the server must have room for three test clients');

  const sender = await connect(senderName);
  // Paper can throttle multiple offline-mode clients from the same source IP.
  await sleep(5200);
  const target = await connect(targetName);
  await sleep(2500);

  // Log the ghost in once so its profile exists in backend offline-player caches, then leave it offline.
  await sleep(5200);
  const ghost = await connect(offlineName);
  await disconnect(ghost);
  await sleep(1000);

  // A non-empty completion response makes this a meaningful offline-cache check.
  const local = await suggestions(sender, 'tell', '');
  assert(local.some((name) => name.toLowerCase() === targetName.toLowerCase()),
    `online target was not suggested: ${JSON.stringify(local)}`);
  assert(!local.some((name) => name.toLowerCase() === senderName.toLowerCase()),
    `sender was suggested to themself: ${JSON.stringify(local)}`);
  assert(!local.some((name) => name.toLowerCase() === offlineName.toLowerCase()),
    `logged-out player was suggested: ${JSON.stringify(local)}`);
  assert(local.filter((name) => name.toLowerCase() === targetName.toLowerCase()).length === 1,
    `target was suggested more than once: ${JSON.stringify(local)}`);

  // Move the target to the second backend so this also exercises Velocity's shared presence directory.
  target.chat('/server paper-2');
  await sleep(3500);
  const remote = await suggestions(sender, 'tell', '');
  assert(remote.some((name) => name.toLowerCase() === targetName.toLowerCase()),
    `cross-backend online target was not suggested: ${JSON.stringify(remote)}`);
  assert(!remote.some((name) => name.toLowerCase() === offlineName.toLowerCase()),
    `offline player was suggested from another backend: ${JSON.stringify(remote)}`);

  await disconnect(target);
  await sleep(2000);
  const afterQuit = await suggestionsOrEmpty(sender, 'tell', '');
  assert(!afterQuit.some((name) => name.toLowerCase() === targetName.toLowerCase()),
    `logged-out target remained in tell candidates: ${JSON.stringify(afterQuit)}`);
  assertHealthy(sender);

  console.log(`RESULT ${JSON.stringify({
    loggedOutPlayerNotSuggested: true,
    senderExcluded: true,
    onlineTargetSuggested: true,
    crossBackendTargetSuggested: true,
    loggedOutTargetRemoved: true,
    onlineCandidates: local,
    crossBackendCandidates: remote,
    afterQuitCandidates: afterQuit
  })}`);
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
