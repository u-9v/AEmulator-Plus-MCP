/* Added for AEmulator Plus, 2026-12-16. GPL-3.0; see LICENSE. */
const { Gecko } = require('./gecko');
const sleep = ms => new Promise(r => setTimeout(r, ms));
const G28 = !!process.env.GECKO28;
let fails = 0;
const ok = (c, m) => { console.log((c ? '  PASS ' : '  FAIL ') + m); if (!c) fails++; };
(async () => {
  const props = JSON.parse(process.argv[3] || '{}');
  const g = new Gecko(process.argv[2], props, { verbose: !!process.env.V, debug: !!process.env.DBG, multi: !!process.env.GECKO28 });
  g.init(!!process.env.DBG);
  await g.start();
  await g.waitFor(m => m.rilMessageType === 'radiostatechange', 3000, 'radio');
  g.send(G28 ? { rilMessageType: 'setRadioEnabled', enabled: true } : { rilMessageType: 'setRadioPower', on: true });
  await sleep(2000);
  const last = t => [...g.events].reverse().find(e => e.rilMessageType === t);
  const lastVoice = () => [...g.events].reverse().find(e => e.rilMessageType === 'networkinfochanged' && e.voiceRegistrationState);
  console.log('== boot');
  ok(last('radiostatechange').radioState === 'ready', 'radio ready');
  ok(last('cardstatechange').cardState === 'ready', 'card ready');
  const icc = Object.assign({}, ...g.events.filter(e => e.rilMessageType === 'iccinfochange' || e.rilMessageType === 'iccimsi'));
  ok(icc.imsi === '310260012345678' && (G28 || icc.msisdn === '+15551234567') && icc.mcc == '310', 'ICC info: IMSI' + (G28 ? '' : ', number') + ', MCC');
  const net = Object.assign({}, ...g.events.filter(e => e.rilMessageType === 'networkinfochanged'));
  ok(net.voiceRegistrationState.connected && net.voiceRegistrationState.type === 'edge', 'registered, voice type edge');
  const opEv = g.events.find(e => e.operator) ; const opr = net.operator || (opEv && opEv.operator) || last('operatorchange');
  ok(opr && opr.longName === 'AEmulator' && opr.mcc == '310', 'operator AEmulator 310/260: ' + JSON.stringify(opr));

  console.log('== incoming call');
  let i = g.mark(); g.ctl('ring +34600111222'); await sleep(600);
  let c = g.since(i).find(e => e.rilMessageType === 'callStateChange');
  ok(c && c.call.state === 4 && c.call.number === '+34600111222' && c.call.isMT === true, 'incoming call reported: ' + JSON.stringify(c && c.call));
  const idx = c.call.callIndex;
  i = g.mark(); g.send({ rilMessageType: 'answerCall', callIndex: idx }); await sleep(600);
  c = g.since(i).find(e => e.rilMessageType === 'callStateChange');
  ok(c && c.call.state === 0, 'answered -> connected: ' + JSON.stringify(c && c.call && c.call.state));
  i = g.mark(); g.ctl('hangup'); await sleep(600);
  c = g.since(i).find(e => e.rilMessageType === 'callDisconnected');
  ok(!!c, 'remote hang-up -> callDisconnected');
  console.log('== missed / rejected call');
  i = g.mark(); g.ctl('ring 0612345678'); await sleep(500);
  c = g.since(i).find(e => e.rilMessageType === 'callStateChange');
  i = g.mark(); g.send({ rilMessageType: 'rejectCall', callIndex: c.call.callIndex }); await sleep(600);
  ok(g.since(i).some(e => e.rilMessageType === 'callDisconnected'), 'reject -> callDisconnected');
  console.log('== call waiting');
  g.ctl('ring 111'); await sleep(500); const a = last('callStateChange').call;
  g.send({ rilMessageType: 'answerCall', callIndex: a.callIndex }); await sleep(500);
  i = g.mark(); g.ctl('ring 222'); await sleep(600);
  c = g.since(i).find(e => e.rilMessageType === 'callStateChange');
  ok(c && c.call.state === 5, 'second call while active is "waiting" (state 5): ' + JSON.stringify(c && c.call.state));
  g.ctl('hangup'); await sleep(400); g.ctl('hangup'); await sleep(400);

  console.log('== outgoing call');
  i = g.mark(); g.send({ rilMessageType: 'dial', number: '600123456', isDialEmergency: false }); await sleep(4800);
  const states = g.since(i).filter(e => e.rilMessageType === 'callStateChange').map(e => e.call.state);
  ok(states.includes(2) && states.includes(3) && states.includes(0), 'dialing -> alerting -> connected, states: ' + states);
  const oc = g.since(i).filter(e => e.rilMessageType === 'callStateChange').pop().call;
  i = g.mark(); g.send({ rilMessageType: 'hangUp', callIndex: oc.callIndex }); await sleep(600);
  ok(g.since(i).some(e => e.rilMessageType === 'callDisconnected'), 'hang up -> callDisconnected');

  console.log('== SMS in');
  const OLD = process.env.OLD_GECKO;
  const smsTests = [
    ['+34600111222', 'Hello from the host', 'short'],
    ...(OLD ? [] : [['Bank', 'Alphanumeric sender', 'alpha sender']]),
    ['+34600111222', 'Ünïcode ✓ 日本語 😀', 'ucs2'],
    ['+34600111222', 'Extension chars: {a} [b] ~ | € ^ \\ end', 'gsm7 extension'],
    ['+34600111222', 'L'.repeat(400), 'long gsm7 (3 parts)'],
    ['+34600111222', '日本'.repeat(80), 'long ucs2 (3 parts)'],
  ];
  for (const [from, body, label] of smsTests) {
    i = g.mark(); g.ctl(`sms ${from}|${body}`); await sleep(700);
    const msgs = g.since(i).filter(e => e.rilMessageType === 'sms-received');
    const bodyGot = msgs.sort((a, b) => ((a.header && a.header.segmentSeq) || 1) - ((b.header && b.header.segmentSeq) || 1)).map(m => m.fullBody).join('');
    const seqs = msgs.map(m => ((m.header && m.header.segmentSeq) || 1) + '/' + ((m.header && m.header.segmentMaxSeq) || 1)).join(',');
    ok(msgs.length > 0 && bodyGot === body && msgs[0].sender === from.replace(/ /g, ''), `${label}: ${msgs.length} part(s) ${seqs}, sender=${msgs[0] && msgs[0].sender}, body ${bodyGot === body ? 'matches' : 'DIFFERS: ' + JSON.stringify(bodyGot).slice(0, 80)}`);
  }
  console.log('== SMS out');
  i = g.mark(); g.log.length = 0;
  g.send({ rilMessageType: 'sendSMS', langIndex: 0, langShiftIndex: 0, number: '+34600999888', SMSC: '', body: 'Hi there', dcs: 0, encodedBodyLength: 8, requestStatusReport: false, segmentMaxSeq: 1, userDataHeaderLength: 0, fullBody: 'Hi there', encodedFullBodyLength: 8, segments: [{ body: 'Hi there', encodedBodyLength: 8 }] });
  await sleep(700);
  ok(g.log.some(l => l.includes('[sent] +34600999888|Hi there')), 'guest SMS decoded by the host: ' + g.log.filter(l => l.includes('[sent]')).join(' '));
  ok(g.since(i).some(e => e.rilMessageType === (G28 ? 'sendSMS' : 'sms-sent')), 'worker reports the message as sent');

  console.log('== SIM states');
  for (const [st, want] of [['ABSENT', G28 ? null : 'absent'], ['READY', 'ready'], ['PIN_REQUIRED', 'pinRequired'], ['PUK_REQUIRED', 'pukRequired'], ['READY', 'ready']]) {
    i = g.mark(); g.ctl('sim ' + st); await sleep(900);
    const cs = g.since(i).filter(e => e.rilMessageType === 'cardstatechange').pop();
    ok(cs && cs.cardState === want, `${st} -> cardState ${cs && cs.cardState}`);
  }
  g.ctl('sim ABSENT'); await sleep(700);
  const net2 = lastVoice();
  ok(net2.voiceRegistrationState.emergencyCallsOnly === true, 'no SIM -> emergency calls only');
  g.ctl('sim PIN_REQUIRED'); await sleep(700);
  i = g.mark(); g.send({ rilMessageType: 'iccUnlockCardLock', lockType: 'pin', pin: '0000' }); await sleep(600);
  let r = g.since(i).find(e => e.rilMessageType === 'iccUnlockCardLock');
  ok(r && r.success === false && r.retryCount === 2, 'wrong PIN -> failure, 2 tries left: ' + JSON.stringify(r && { s: r.success, n: r.retryCount, e: r.errorMsg }));
  i = g.mark(); g.send({ rilMessageType: 'iccUnlockCardLock', lockType: 'pin', pin: '1234' }); await sleep(1200);
  r = g.since(i).find(e => e.rilMessageType === 'iccUnlockCardLock');
  ok(r && r.success === true, 'right PIN accepted');
  ok(g.since(i).some(e => e.rilMessageType === 'cardstatechange' && e.cardState === 'ready'), 'card ready after PIN');
  g.ctl('sim PIN_REQUIRED'); await sleep(600);
  for (let k = 0; k < 3; k++) { g.send({ rilMessageType: 'iccUnlockCardLock', lockType: 'pin', pin: '9999' }); await sleep(400); }
  await sleep(500);
  ok(last('cardstatechange').cardState === 'pukRequired', '3 wrong PINs -> PUK required');
  i = g.mark(); g.send({ rilMessageType: 'iccUnlockCardLock', lockType: 'puk', puk: '12345678', newPin: '4321' }); await sleep(1200);
  r = g.since(i).find(e => e.rilMessageType === 'iccUnlockCardLock');
  ok(r && r.success === true && last('cardstatechange').cardState === 'ready', 'PUK unlocks the card');

  console.log('== radio / network');
  i = g.mark(); g.ctl('signal 5'); await sleep(500);
  ok(g.since(i).some(e => e.rilMessageType === 'signalstrengthchange' && (e.gsmSignalStrength === 5 || (e.voice && e.voice.signalStrength === -103))), 'signal 5 reported');
  i = g.mark(); g.ctl('tech 3'); await sleep(900);
  ok(g.since(i).filter(e => e.rilMessageType === 'networkinfochanged').some(e => e.voiceRegistrationState && e.voiceRegistrationState.type === 'umts'), 'technology 3 -> umts');
  i = g.mark(); g.send(G28 ? { rilMessageType: 'setRadioEnabled', enabled: false } : { rilMessageType: 'setRadioPower', on: false }); await sleep(800);
  ok(last('radiostatechange').radioState === 'off', 'radio power off -> off');
  g.send(G28 ? { rilMessageType: 'setRadioEnabled', enabled: true } : { rilMessageType: 'setRadioPower', on: true }); await sleep(1500);
  ok(last('radiostatechange').radioState === 'ready' && lastVoice().voiceRegistrationState.connected, 'radio power on -> ready and registered again');
  i = g.mark(); g.send({ rilMessageType: 'getAvailableNetworks', requestId: 'n1' }); await sleep(700);
  r = g.since(i).find(e => e.rilMessageType === 'getAvailableNetworks');
  ok(r && r.networks && r.networks.length === 2, 'available networks: ' + JSON.stringify(r && (r.networks || r)).slice(0, 200));
  i = g.mark(); g.send({ rilMessageType: 'sendUSSD', ussd: '*100#', requestId: 'u1', rilRequestId: 'u1' }); await sleep(900);
  ok(g.since(i).some(e => e.rilMessageType.toLowerCase() === 'ussdreceived'), 'USSD answered');
  g.send({ rilMessageType: 'setPreferredNetworkType', networkType: 1 }); await sleep(800);
  ok(lastVoice().voiceRegistrationState.type === 'edge', 'GSM-only preference limits the network to 2G');
  console.log(fails ? `\n${fails} FAILED` : '\nALL PASSED');
  g.stop(); process.exit(fails ? 1 : 0);
})().catch(e => { console.error('ERROR', e); process.exit(2); });
