/* Added for AEmulator Plus, 2026-12-16. GPL-3.0; see LICENSE. */
// Gecko 18 worker: PIN lock query/enable/disable, PIN change, hold/resume, call waiting. Usage: HARNESS_JAR=harness.jar node t_extra.js <modules dir>
const { Gecko } = require('./gecko'); const sleep = ms => new Promise(r => setTimeout(r, ms));
(async () => {
  const g = new Gecko(process.argv[2], { 'ro.moz.ril.simstate_extra_field': 'true' }, {});
  g.init(false); await g.start(); await g.waitFor(m => m.rilMessageType === 'radiostatechange');
  g.send({ rilMessageType: 'setRadioPower', on: true }); await sleep(1800);
  const show = async (label, fn, type, ms = 700) => { const i = g.mark(); fn(); await sleep(ms); const e = g.since(i).filter(x => !type || x.rilMessageType === type); console.log('##', label, JSON.stringify(e.map(x => ({ t: x.rilMessageType, ok: x.success, en: x.enabled, retry: x.retryCount, err: x.errorMsg, st: x.call && x.call.state, idx: x.call && x.call.callIndex }))).slice(0, 300)); };
  await show('query PIN lock (expect disabled)', () => g.send({ rilMessageType: 'iccGetCardLock', lockType: 'pin' }), 'iccGetCardLock');
  await show('enable PIN lock, wrong pin', () => g.send({ rilMessageType: 'iccSetCardLock', lockType: 'pin', enabled: true, pin: '0000' }), 'iccSetCardLock');
  await show('enable PIN lock, right pin', () => g.send({ rilMessageType: 'iccSetCardLock', lockType: 'pin', enabled: true, pin: '1234' }), 'iccSetCardLock');
  await show('query PIN lock (expect enabled)', () => g.send({ rilMessageType: 'iccGetCardLock', lockType: 'pin' }), 'iccGetCardLock');
  await show('change PIN 1234 -> 5678', () => g.send({ rilMessageType: 'iccSetCardLock', lockType: 'pin', pin: '1234', newPin: '5678' }), 'iccSetCardLock');
  await show('disable lock with OLD pin (expect fail)', () => g.send({ rilMessageType: 'iccSetCardLock', lockType: 'pin', enabled: false, pin: '1234' }), 'iccSetCardLock');
  await show('disable lock with NEW pin', () => g.send({ rilMessageType: 'iccSetCardLock', lockType: 'pin', enabled: false, pin: '5678' }), 'iccSetCardLock');
  // hold / resume / second call
  g.ctl('ring 111'); await sleep(500); let c = [...g.events].reverse().find(e => e.rilMessageType === 'callStateChange').call;
  g.send({ rilMessageType: 'answerCall', callIndex: c.callIndex }); await sleep(500);
  await show('hold the active call', () => g.send({ rilMessageType: 'holdCall', callIndex: c.callIndex }), 'callStateChange');
  await show('resume it', () => g.send({ rilMessageType: 'resumeCall', callIndex: c.callIndex }), 'callStateChange');
  g.ctl('ring 222'); await sleep(500);
  const w = [...g.events].reverse().find(e => e.rilMessageType === 'callStateChange').call;
  await show('answer the waiting call (first goes on hold)', () => g.send({ rilMessageType: 'answerCall', callIndex: w.callIndex }), 'callStateChange', 900);
  g.stop();
})();
