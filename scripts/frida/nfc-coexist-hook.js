// Emit our ECP annotation AND stay an HCE card at the same time, with no toggle.
//
// Why a hook: the framework cannot ask for this. computeDiscoveryParameters turns host routing on
// only for reader-mode flags == 0x1000 or a tech mask of 0, and a tech mask of 0 means the NFCC
// never polls, so the annotation (a polling-loop frame) never reaches the air (measured
// 2026-11-16, (project notes). Default discovery, with no reader mode, already polls AND
// listens, so the NFCC can interleave the two; the framework just never pairs that with an
// annotation.
//
// What it does: wraps NativeNfcManager.enableDiscovery(params, restart) in the NFC service
// (com.google.android.nfc). When the params carry an annotation (only our app sets one) and
// poll tech A, it calls the native doEnableDiscovery with host routing forced ON and, depending
// on VARIANT, reader mode left on ("rm") or passed as OFF ("norm", i.e. normal discovery:
// listening enabled, tech-A poll, our annotation). Everything else passes through unchanged.
//
// Use with namedrop-card on the UNPRIV arm (flags 0x1181 = tech A + 0x1000 + hygiene, held, one
// frame), as root, frida-server 17.24.3:
//   frida -U -p $(adb shell pidof com.google.android.nfc) -l scripts/frida/nfc-coexist-hook.js -q -t inf
// Switch variant live from the REPL:  setVariant("norm") / setVariant("rm") / setVariant("off")
// Score from libnfc_nci, not from this log: tech_mask = 01, "enable polling", and listen/HCE
// routing staying up. Detaching restores the original implementation.

// norm       reader mode passed OFF  -> ⛔ native swaps our frame for the 5-byte default frame
// rm         reader mode ON + routing -> ⛔ native still calls NFA_DisableListening (not a card)
// rm-listen  rm, and that one NFA_DisableListening is swallowed -> poll A + our frame + listen
// off        pass everything through (the unhooked control)
var VARIANT = "rm-listen";
var IN_OURS = false;

// ---- Activation guard (2026-11-29) ------------------------------------------------------------
// Our app re-arms reader mode every 150/500 ms, and each re-arm reconfigures the NFCC, which tears
// down a card activation in flight. The app only learns of an activation at its first APDU, 50-80 ms
// in, so a re-arm landing there killed the iPhone's first SELECT: 3 of 4 hiccups in run 9
// (evidence take pixel-post-exchange-silence-20261129). The NFC service knows at
// HostEmulationManager.onHostEmulationActivated. So, while a card activation is live, this DROPS
// our app's re-arms (setReaderMode with flags != 0 from com.namedrop.card) at the binder entry,
// before NfcService does anything with them.
//
// ⚠️ Deliberately minimal, because the 2026-11-20 guard (nfc-coexist-hook.guard-experiment.js) was
// followed by an iPhone polling collapse (confounded with NFC service restarts, never separated):
//  - it never calls back into the NFC stack: a dropped re-arm is simply not made, exactly what the
//    app's own "cycle-on DEFERRED" already does; the app's next tick re-arms normally;
//  - it touches only our package's re-arms; flags 0 (giving up reader mode, e.g. onPause) and every
//    other caller always pass;
//  - capped at GUARD_MAX_MS, so a missed deactivation cannot hold anything longer;
//  - with guard off (-P {"guard":false}) none of these interceptors are installed at all.
// The old one also hooked too late: setReaderMode calls onHostEmulationDeactivated (telling our
// service the session is over) BEFORE enableDiscovery, so a guard at enableDiscovery let it through.
var GUARD = false;
var GUARD_PKG = "com.namedrop.card";
var GUARD_MAX_MS = 1500;
var CARD_SINCE = 0;          // ms timestamp of the live card activation, 0 = none
var GUARD_DROPS = 0;

// The annotation the app sends for a listen-only gap. Never aired: the gap polls nothing.
// Keep in step with EcpEmitter.GAP_ANNOTATION_HEX.
var GAP_HEX = "4e4447415000";   // "NDGAP\0"

function hex(a) {
  if (a === null) return "null";
  var s = "";
  for (var i = 0; i < a.length; i++) s += ("0" + (a[i] & 0xff).toString(16)).slice(-2);
  return s;
}

function log(o) {
  console.log("NFCHOOK " + JSON.stringify(Object.assign({ t: Date.now(), variant: VARIANT }, o)));
}

globalThis.setVariant = function (v) {
  VARIANT = v;
  log({ ev: "variant" });
  return v;
};

// Non-interactive runs: frida ... -P '{"variant":"rm"}'
rpc.exports = {
  init: function (stage, params) {
    if (params && params.variant) setVariant(params.variant);
    // The guard is decided HERE, not at load: frida-inject hands -P params to init(), which can run
    // after the top-level Java.perform below.
    if (params && params.guard === true && !GUARD) {
      GUARD = true;
      Java.perform(function () {
        try { installGuard(); log({ ev: "guard", on: true, max_ms: GUARD_MAX_MS }); }
        catch (e) { GUARD = false; log({ ev: "guard", on: false, err: String(e) }); }   // never fatal
      });
    } else if (!GUARD) {
      log({ ev: "guard", on: false });
    }
  }
};

Java.perform(function () {
  var M = Java.use("com.android.nfc.dhimpl.NativeNfcManager");
  var enable = M.enableDiscovery.overload("com.android.nfc.NfcDiscoveryParameters", "boolean");
  enable.implementation = function (p, restart) {
    var tech = p.getTechMask();
    var lp = p.shouldEnableLowPowerDiscovery();
    var rm = p.shouldEnableReaderMode();
    var hr = p.shouldEnableHostRouting();
    var ann = p.techAPollingLoopAnnotation();
    var extra = p.extraAnnotation();
    var ours = ann !== null && (tech & 1) !== 0 && VARIANT !== "off";
    if (ours && hex(ann) === GAP_HEX) {
      // The app's listen-only gap (2026-11-29): polling OFF (no field, no frame of any kind, the
      // default 6A01CF0000 included), HCE listening ON, so the iPhone's NameDrop reader can poll us.
      // Done here, natively, because the framework's own polling-off reader mode (flags 0x1000)
      // latches polling off in NfcService (mPollingDisableDeathRecipients) until a flags-0 call,
      // which airs the default frame. NfcService never sees a polling-off request this way.
      log({ ev: "gap", tech_in: tech, restart: restart });
      return this.doEnableDiscovery(0, false, false, true, null, null, restart);
    }
    if (!ours) {
      log({ ev: "pass", tech: tech, lp: lp, rm: rm, hr: hr, ann: hex(ann), restart: restart });
      return enable.call(this, p, restart);
    }
    var rmOut = VARIANT === "rm" || VARIANT === "rm-listen";
    log({ ev: "rewrite", tech: tech, lp_in: lp, rm_in: rm, hr_in: hr,
          rm_out: rmOut, hr_out: true, lp_out: false, ann: hex(ann), restart: restart });
    IN_OURS = VARIANT === "rm-listen";
    try {
      this.doEnableDiscovery(tech, false, rmOut, true, ann, extra, restart);
    } finally {
      IN_OURS = false;
    }
  };
  // Callers that ART compiled with enableDiscovery INLINED never reach the hook above: Frida
  // replaces the method, not the copies already built into its callers. Seen 2026-12-02: from
  // 20:55:58 on (and from the start after a reboot, the profile having made them AOT-hot) every
  // gap was polled onto the air as a plain type-A frame -- Apple Wallet on the iPhone -- while the
  // hook said "installed". So send every call site back to the interpreter, where the call is a
  // real call again. The call sites, from dexdump of NfcNciApexGoogle@372038780: all four are
  // invoke-interface DeviceHost.enableDiscovery. Re-check them after an NFC module update.
  // "installed" FIRST: the Engine waits for it and kills frida-inject on its timeout, and a kill
  // mid-script leaves the agent stuck in the NFC service until a reboot (a Frida trap). On a
  // re-attach (Stop, then Start) the deopt below once took over 10 s (2026-12-02 21:23:49), the
  // timeout fired, and every later Start ran unhooked. So report first, then deopt off this thread.
  log({ ev: "installed" });
  setTimeout(function () { Java.perform(deoptCallers); }, 0);
});

function deoptCallers() {
  var sites = [
    ["com.android.nfc.NfcService", "applyRouting", ["boolean"]],
    ["com.android.nfc.NfcService", "clearT3tIdentifiersCache", []],
    ["com.android.nfc.NfcService$NfcServiceHandler", "handleMessage", ["android.os.Message"]],
  ];
  sites.forEach(function (st) {
    var name = st[0] + "." + st[1];
    try {
      var m = Java.use(st[0])[st[1]];
      var o = m.overload.apply(m, st[2]);
      // A method a previous session already sent back to the interpreter stays there after its
      // detach; asking again is where the slow re-attach was, so skip it.
      var already = false;
      try { already = Java.isMethodDeoptimized(o); } catch (e0) { already = false; }
      if (already) { log({ ev: "deopt", method: name, deoptimized: true, already: true }); return; }
      Java.deoptimizeMethod(o);
      var ok = null;
      try { ok = Java.isMethodDeoptimized ? Java.isMethodDeoptimized(o) : null; } catch (e2) { ok = null; }
      log({ ev: "deopt", method: name, deoptimized: ok });
    } catch (e) {
      log({ ev: "deopt", method: name, err: String(e) });   // never fatal: the gap watch still guards
    }
  });
}

function installGuard() {
  var H = Java.use("com.android.nfc.cardemulation.HostEmulationManager");
  var act = H.onHostEmulationActivated.overload();
  act.implementation = function () {
    CARD_SINCE = Date.now();
    return act.call(this);
  };
  var deact = H.onHostEmulationDeactivated.overload();
  deact.implementation = function () {
    CARD_SINCE = 0;
    return deact.call(this);
  };
  var S = Java.use("com.android.nfc.NfcService$NfcAdapterService");
  var srm = S.setReaderMode.overload("android.os.IBinder", "android.nfc.IAppCallback", "int",
      "android.os.Bundle", "java.lang.String");
  srm.implementation = function (binder, cb, flags, extras, pkg) {
    var since = CARD_SINCE;
    if (since !== 0 && flags !== 0 && pkg === GUARD_PKG) {
      var age = Date.now() - since;
      if (age < GUARD_MAX_MS) {
        GUARD_DROPS++;
        log({ ev: "drop", flags: flags, card_ms: age, n: GUARD_DROPS });
        return;   // the re-arm is not made; the app's next tick re-arms after the session
      }
      CARD_SINCE = 0;   // stale: a deactivation we did not see; stop guarding
      log({ ev: "guard_stale", card_ms: age });
    }
    return srm.call(this, binder, cb, flags, extras, pkg);
  };
}

// Native witness: does this discovery config switch the NFCC's LISTEN side off? libnfc_nci
// logs nothing for it, so watch the calls themselves. A held tech-A reader mode with listening
// disabled is not a card, whatever host routing says.
(function () {
  var mod = Process.findModuleByName("libnfc_nci_jni.so");
  if (mod === null) { log({ ev: "native", err: "libnfc_nci_jni.so not loaded" }); return; }
  var dis = mod.findExportByName("_Z20NFA_DisableListeningv");
  if (dis !== null) {
    var orig = new NativeFunction(dis, "uint8", []);
    Interceptor.replace(dis, new NativeCallback(function () {
      if (IN_OURS) {
        log({ ev: "native", sym: "_Z20NFA_DisableListeningv", suppressed: true });
        return 0; // NFA_STATUS_OK
      }
      log({ ev: "native", sym: "_Z20NFA_DisableListeningv" });
      return orig();
    }, "uint8", []));
  }
  ["_Z19NFA_EnableListeningv",
   "_Z25nfa_dm_change_listen_maskjh"].forEach(function (sym) {
    var a = mod.findExportByName(sym);
    if (a === null) { log({ ev: "native", sym: sym, err: "no export" }); return; }
    Interceptor.attach(a, {
      onEnter: function (args) {
        var o = { ev: "native", sym: sym };
        if (sym.indexOf("change_listen_mask") >= 0) { o.mask = args[0].toInt32(); o.arg1 = args[1].toInt32() & 0xff; }
        log(o);
      }
    });
  });
  log({ ev: "native", installed: true });
})();
