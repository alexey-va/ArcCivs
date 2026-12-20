import assert from 'node:assert/strict';
import { expect, test, waitUntil } from '@drownek/plugwright';
import nbt from 'prismarine-nbt';

const cityName = 'Paper Test Hall';
const selectionHint = 'Choose a location';
const previewExpired = 'The preview ended. Choose the building again.';

function observe(bot) {
  const view = { dialog: null, bars: [] };
  bot._client.on('show_dialog', ({ dialog }) => {
    view.dialog = nbt.simplify(dialog.data);
  });
  bot._client.on('clear_dialog', () => { view.dialog = null; });
  bot._client.on('action_bar', ({ text }) => view.bars.push(JSON.stringify(text)));
  return view;
}

function actionId(view, button) {
  const dialog = view.dialog;
  const entries = dialog?.actions ?? dialog?.type?.actions ?? [dialog?.action ?? dialog?.type?.action];
  const candidates = entries.filter(entry => {
    const action = entry?.action ?? entry;
    return action?.type === 'minecraft:dynamic/custom' &&
      action.id?.startsWith('arccivs:dialog/') && action.id.endsWith(`/${button}`);
  });
  assert.ok(candidates.length <= 1, `Ambiguous dialog action ${button}`);
  const entry = candidates[0];
  return (entry?.action ?? entry)?.id;
}

function varInt(value) {
  const bytes = [];
  do {
    const byte = value & 0x7f;
    value >>>= 7;
    bytes.push(byte | (value ? 0x80 : 0));
  } while (value);
  return Buffer.from(bytes);
}

function click(player, id, fields) {
  const action = Buffer.from(id);
  const named = nbt.writeUncompressed(nbt.comp(fields));
  // Protocol 777 takes length-prefixed anonymous NBT. The named root's empty name occupies two bytes.
  const payload = Buffer.concat([named.subarray(0, 1), named.subarray(3)]);
  player.bot._client.writeRaw(Buffer.concat([
    Buffer.from([0x44]), varInt(action.length), action, varInt(payload.length), payload,
  ]));
}

async function clickAction(player, view, button, signal, fields = {}) {
  await waitUntil(() => actionId(view, button) !== undefined,
    { signal, timeout: 10000, message: `Missing ${button} in the server dialog` });
  click(player, actionId(view, button), fields);
}

async function chooseLocation(player, view, signal) {
  let nextRequest = 0;
  await waitUntil(() => {
    if (actionId(view, 'found')) return true;
    if (Date.now() >= nextRequest) {
      player.chat('/city');
      nextRequest = Date.now() + 1000;
    }
    return false;
  }, { signal, timeout: 25000, message: 'Settlement welcome dialog never opened after startup' });
  await clickAction(player, view, 'found', signal);
  await clickAction(player, view, 'style_0', signal);
  const before = view.bars.length;
  await clickAction(player, view, 'prepare', signal, { city_name: nbt.string(cityName) });
  await waitForBar(view, before, selectionHint, signal);
}

async function waitForBar(view, from, expected, signal) {
  await waitUntil(() => view.bars.slice(from).some(bar => bar.includes(expected)),
    { signal, timeout: 15000, message: `Action bar did not contain ${expected}` });
}

async function clickGround(player, signal) {
  const target = player.bot.entity.position.clone().set(0, 64, 0);
  await waitUntil(() => player.bot.blockAt(target)?.name === 'stone',
    { signal, timeout: 10000, message: 'Selection target is not a loaded stone block' });
  await player.bot.lookAt(target.offset(0.5, 1, 0.5), false);
  await player.bot.activateBlock(player.bot.blockAt(target));
}

test('founding form selects a site, supports cancellation and clears the preview on reconnect',
  async ({ player, server, signal }) => {
    assert.equal(player.bot.version, '26.3');
    assert.equal(player.bot.protocolVersion, 777);
    const view = observe(player.bot);
    server.execute('minecraft:fill -5 64 -5 5 64 5 stone');
    await player.teleport(0.5, 65, 2.5);

    await player.setGameMode('creative');
    await chooseLocation(player, view, signal);
    const beforeCancel = view.bars.length;
    player.bot.setControlState('sneak', true);
    try {
      await clickGround(player, signal);
      await waitForBar(view, beforeCancel, 'Placement cancelled.', signal);
    } finally {
      player.bot.setControlState('sneak', false);
    }
    player.chat('/civs preview');
    await expect(player).toHaveReceivedMessage(previewExpired);

    await player.setGameMode('survival');
    await chooseLocation(player, view, signal);
    const beforePreview = view.bars.length;
    await clickGround(player, signal);
    await waitForBar(view, beforePreview, 'Location selected', signal);
    player.chat('/city');
    await waitUntil(() => actionId(view, 'placement') && JSON.stringify(view.dialog).includes(cityName),
      { signal, timeout: 10000, message: 'The chosen site did not open its building preview' });

    await player.rejoin();
    const rejoined = observe(player.bot);
    player.chat('/civs preview');
    await expect(player).toHaveReceivedMessage(previewExpired);
    await chooseLocation(player, rejoined, signal);
    server.execute(`minecraft:execute if block 0 64 0 stone if block 0 65 2 air if block 0 65 -2 air run tellraw ${player.username} {"text":"Unchanged placement site"}`);
    await expect(player).toHaveReceivedMessage('Unchanged placement site');
  },
);
