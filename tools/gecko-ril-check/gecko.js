/* Added for AEmulator Plus, 2026-12-16. GPL-3.0; see LICENSE. */
// Loads Gecko's own ril_worker.js (from a Firefox OS image) and connects it to the JVM modem harness.
const vm = require('vm'), fs = require('fs'), { spawn } = require('child_process');
// harness.jar: see README.md; the Kotlin standard library is only needed when the jar was built without -include-runtime
const JAVA_CP = process.env.HARNESS_JAR || 'harness.jar';

function patch(src) {
  // SpiderMonkey-only syntax the worker uses: "for each (let x in o)" iterates values
  return src.replace(/for\s+each\s*\(\s*(let|var)\s+(\w+)\s+in\s+([^)]+)\)/g, 'for ($1 $2 of __values($3))');
}

class Gecko {
  constructor(modulesDir, props = {}, opts = {}) {
    this.events = []; this.log = []; this.props = props; this.opts = opts; this.waiters = [];
    this.multi = !!opts.multi;
    const self = this;
    const g = {
      console, setTimeout, clearTimeout, __values: o => o == null ? [] : Object.values(o),
      dump: s => { if (opts.debug) process.stderr.write('[worker] ' + s); },
      postMessage: m => { self.events.push(JSON.parse(JSON.stringify(m))); self._onEvent(m); },
      postRILMessage: (a, b) => { const data = self.multi ? b : a; self.child.stdin.write(Buffer.from(data)); },
      libcutils: { property_get: (k, d) => (k in props ? props[k] : d), property_set() {} },
      libnetutils: {}, netHelpers: {},
      importScripts: (...names) => { for (const n of names) {
        if (n === 'systemlibs.js' || n.endsWith('require.js')) continue;
        if (n.startsWith('resource://gre/modules/')) { const rel = n.replace('resource://gre/modules/', ''); const ff = modulesDir + '/' + rel; if (fs.existsSync(ff)) vm.runInContext(patch(fs.readFileSync(ff, 'utf8')), self.ctx, { filename: rel }); continue; }
        const f = modulesDir + '/' + n; if (!fs.existsSync(f)) continue;
        vm.runInContext(patch(fs.readFileSync(f, 'utf8')), self.ctx, { filename: n });
      } },
    };
    g.require = (url) => {
      const rel = url.replace('resource://gre/modules/', '');
      if (self.modCache[rel]) return self.modCache[rel].exports;
      const f = modulesDir + '/' + rel;
      const mod = { exports: {} }; self.modCache[rel] = mod;
      const fn = vm.runInContext('(function(exports, module, require){' + patch(fs.readFileSync(f, 'utf8')) + '\n})', self.ctx, { filename: rel });
      fn(mod.exports, mod, g.require);
      return mod.exports;
    };
    this.modCache = {};
    g.self = g; g.window = g; g.Components = undefined;
    this.ctx = vm.createContext(g);
    vm.runInContext('this.ctypes = undefined; for (const m of ["slice","map","forEach","filter","indexOf","join","concat","some","every"]) if (!Array[m]) Array[m] = function(a, ...r) { return Array.prototype[m].apply(a, r); };', this.ctx);
    vm.runInContext(patch(fs.readFileSync(modulesDir + '/ril_worker.js', 'utf8')), this.ctx, { filename: 'ril_worker.js' });
    this.Uint8Array = vm.runInContext('Uint8Array', this.ctx);
  }
  start(args = []) {
    this.fifo = '/tmp/ctl-' + process.pid + '-' + Math.random().toString(36).slice(2);
    require('child_process').execSync('mkfifo ' + this.fifo);
    const quirks = Object.entries(this.props).filter(([k]) => k.startsWith('ro.moz.ril.')).map(([k, v]) => `${k}=${v}`);
    this.child = spawn('java', ['-cp', JAVA_CP + (process.env.KOTLIN_STDLIB ? ':' + process.env.KOTLIN_STDLIB : ''), 'HarnessKt', ...quirks, 'ctl=' + this.fifo, ...args],
      { stdio: ['pipe', 'pipe', 'pipe'] });
    this.child.stderr.on('data', d => { for (const l of d.toString().split('\n')) if (l) { this.log.push(l); if (this.opts.verbose) console.log('   ', l); } });
    this.child.stdout.on('data', d => {
      const a = new this.Uint8Array(d);
      if (this.multi) this.ctx.onRILMessage(0, a); else this.ctx.onRILMessage(a);
    });
    this.ctlFd = fs.openSync(this.fifo, 'w');
    return new Promise(r => setTimeout(r, 1200));
  }
  _onEvent(m) {
    if (this.opts.verbose) console.log('  <evt>', JSON.stringify(m).slice(0, 260));
    this.waiters = this.waiters.filter(w => { if (w.pred(m)) { w.res(m); return false; } return true; });
  }
  send(msg) { this.ctx.onmessage({ data: this.multi ? Object.assign({ rilMessageClientId: 0 }, msg) : msg }); }
  init(debug = false) {
    if (!this.multi) { this.send({ rilMessageType: 'setInitialOptions', debug, cellBroadcastDisabled: false }); return; }
    const p = k => this.props['ro.moz.ril.' + k] === 'true';
    this.ctx.onmessage({ data: { rilMessageType: 'setInitialOptions', debug, cellBroadcastDisabled: false, rilEmergencyNumbers: '112,911',
      quirks: { callstateExtraUint32: p('callstate_extra_int'), v5Legacy: p('v5_legacy'), requestUseDialEmergencyCall: p('dial_emergency_call'),
        simAppStateExtraFields: p('simstate_extra_field'), extraUint2ndCall: p('extra_int_2nd_call'), haveQueryIccLockRetryCount: p('query_icc_count'),
        sendStkProfileDownload: p('send_stk_profile_dl'), dataRegistrationOnDemand: p('data_reg_on_demand') } } });
    this.ctx.onmessage({ data: { rilMessageType: 'registerClient', clientId: 0 } });
  }
  ctl(line) { fs.writeSync(this.ctlFd, line + '\n'); }
  waitFor(pred, ms = 3000, label = '') {
    const hit = this.events.find(pred); if (hit) return Promise.resolve(hit);
    return new Promise((res, rej) => {
      const t = setTimeout(() => rej(new Error('timeout waiting for ' + label)), ms);
      this.waiters.push({ pred, res: m => { clearTimeout(t); res(m); } });
    });
  }
  mark() { return this.events.length; }
  since(i) { return this.events.slice(i); }
  stop() { try { fs.closeSync(this.ctlFd); this.child.stdin.end(); this.child.kill(); fs.unlinkSync(this.fifo); } catch (e) {} }
}
module.exports = { Gecko };
