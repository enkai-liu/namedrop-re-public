// Frida 17 dropped the bundled Java bridge from GumJS. The frida CLI REPL still injects it, but
// frida-inject (what the app's root engine uses) does not, so expose it as the old global before
// nfc-coexist-hook.js runs. Imported first by nfc-coexist-hook.entry.js.
import Java from "frida-java-bridge";
globalThis.Java = Java;
