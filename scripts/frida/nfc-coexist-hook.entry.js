// Bundle entry for frida-inject: Java global first, then the unchanged hook. ESM evaluates imports
// in order, so java-global.js has run before the hook's top-level Java.perform.
import "./java-global.js";
import "./nfc-coexist-hook.js";
