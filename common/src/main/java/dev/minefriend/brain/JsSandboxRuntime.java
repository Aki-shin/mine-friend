package dev.minefriend.brain;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.minefriend.shaded.mozilla.javascript.ClassShutter;
import dev.minefriend.shaded.mozilla.javascript.Context;
import dev.minefriend.shaded.mozilla.javascript.ContextFactory;
import dev.minefriend.shaded.mozilla.javascript.NativeArray;
import dev.minefriend.shaded.mozilla.javascript.NativeJavaArray;
import dev.minefriend.shaded.mozilla.javascript.Function;
import dev.minefriend.shaded.mozilla.javascript.Scriptable;
import dev.minefriend.shaded.mozilla.javascript.ScriptableObject;
import dev.minefriend.shaded.mozilla.javascript.Undefined;
import dev.minefriend.shaded.mozilla.javascript.Wrapper;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;
import java.util.Set;

/**
 * Isolated Rhino sandbox configuration: explicit {@link ClassShutter} allowlist,
 * instruction-observer wall-clock timeouts ({@link Context#getCurrentContext()}),
 * JSON marshalling, and regex-safe ES6 {@code const}/{@code let} normalization.
 */
final class JsSandboxRuntime {

    private static final Set<String> ALLOWED_SANDBOX_EXACT_CLASSES = Set.of(
            "dev.minefriend.brain.BotHardwareBridge",
            "dev.minefriend.brain.BotActuatorApi",
            "dev.minefriend.brain.BotSensorsApi",
            "dev.minefriend.brain.BotCognitionBridges",
            "dev.minefriend.brain.BotCognitionBridges$StateBridgeApi",
            "dev.minefriend.brain.BotCognitionBridges$MapBridgeApi",
            "dev.minefriend.brain.BotCognitionBridges$PeersApi",
            "dev.minefriend.brain.BotCognitionBridges$EventsApi",
            "java.lang.Object",
            "java.lang.String",
            "java.lang.Boolean",
            "java.lang.Number",
            "java.lang.Integer",
            "java.lang.Long",
            "java.lang.Double",
            "java.lang.Float",
            "java.lang.Short",
            "java.lang.Byte",
            "java.lang.Character",
            "java.lang.Math",
            "java.util.List",
            "java.util.ArrayList",
            "java.util.LinkedList",
            "java.util.Map",
            "java.util.HashMap",
            "java.util.LinkedHashMap",
            "java.util.Set",
            "java.util.HashSet",
            "java.util.LinkedHashSet",
            "java.util.Collection"
    );

    private static final Set<String> REGEX_PREFIX_KEYWORDS = Set.of(
            "return", "case", "throw", "in", "instanceof", "typeof", "void",
            "delete", "new", "of", "else", "do", "yield", "await"
    );

    private JsSandboxRuntime() {}

    static boolean isAllowedSandboxClass(String rawName) {
        if (rawName == null || rawName.isEmpty()) return false;
        String fullClassName = rawName;
        while (fullClassName.startsWith("[")) {
            fullClassName = fullClassName.substring(1);
            if (fullClassName.startsWith("L") && fullClassName.endsWith(";")) {
                fullClassName = fullClassName.substring(1, fullClassName.length() - 1);
            } else {
                // Primitive array descriptors ([I, [D, [B, etc.)
                return fullClassName.length() == 1;
            }
        }
        if (fullClassName.startsWith("dev.minefriend.brain.BotHardwareBridge$")) return true;
        if (fullClassName.equals("dev.minefriend.events.EventBusQueue$RepeatedActivitySnapshot")) return true;
        if (fullClassName.equals("dev.minefriend.world.FriendActionTracker$FriendTelemetryView")) return true;
        if (fullClassName.startsWith("java.util.Collections$")) return true;
        if (fullClassName.startsWith("java.util.ImmutableCollections$")) return true;
        if (fullClassName.startsWith("java.util.Arrays$")) return true;
        return ALLOWED_SANDBOX_EXACT_CLASSES.contains(fullClassName);
    }

    private static final ClassShutter SANDBOX_SHUTTER = JsSandboxRuntime::isAllowedSandboxClass;

    static final class QueryTimeoutError extends Error {
        QueryTimeoutError(String message) { super(message); }
    }

    static final class TimedQueryContext extends Context {
        boolean hasDeadline;
        long deadlineNs;
        int budgetMs;
        TimedQueryContext(ContextFactory factory) { super(factory); }
    }

    private static final class TimedQueryContextFactory extends ContextFactory {
        @Override
        protected Context makeContext() {
            TimedQueryContext cx = new TimedQueryContext(this);
            cx.setLanguageVersion(Context.VERSION_ES6);
            cx.setOptimizationLevel(-1);
            cx.setMaximumInterpreterStackDepth(256);
            cx.setClassShutter(SANDBOX_SHUTTER);
            cx.getWrapFactory().setJavaPrimitiveWrap(false);
            cx.setInstructionObserverThreshold(5_000);
            return cx;
        }

        @Override
        protected void observeInstructionCount(Context cx, int instructionCount) {
            if (cx instanceof TimedQueryContext tc && tc.hasDeadline && (System.nanoTime() - tc.deadlineNs) >= 0L) {
                throw new QueryTimeoutError("JS execution timed out after " + tc.budgetMs + "ms");
            }
        }
    }

    private static final TimedQueryContextFactory TIMED_QUERY_FACTORY = new TimedQueryContextFactory();

    static final int MAX_SANDBOX_STRING_LEN = 262_144;
    static final int MAX_SANDBOX_ARRAY_LEN = 65_536;

    private static final String MEMORY_GUARD_JS =
            "(function(maxStr, maxArr) {" +
            "  var OrigArray = Array;" +
            "  var origRepeat = String.prototype.repeat;" +
            "  if (typeof origRepeat === 'function') {" +
            "    String.prototype.repeat = function(count) {" +
            "      var s = String(this);" +
            "      var n = Number(count);" +
            "      if (!isFinite(n) || n < 0) throw new RangeError('String.repeat invalid count');" +
            "      var f = Math.floor(n);" +
            "      if (s.length > 0 && f > Math.floor(maxStr / s.length)) {" +
            "        throw new RangeError('String.repeat exceeds sandbox limit (' + maxStr + ')');" +
            "      }" +
            "      return origRepeat.call(s, f);" +
            "    };" +
            "  }" +
            "  var origPadStart = String.prototype.padStart;" +
            "  if (typeof origPadStart === 'function') {" +
            "    String.prototype.padStart = function(targetLength, padString) {" +
            "      var s = String(this);" +
            "      var n = Number(targetLength);" +
            "      if (!isFinite(n) || n < 0) n = 0;" +
            "      n = Math.floor(n);" +
            "      if (n > maxStr) throw new RangeError('String.padStart exceeds sandbox limit (' + maxStr + ')');" +
            "      var p = padString === undefined ? undefined : String(padString);" +
            "      return origPadStart.call(s, n, p);" +
            "    };" +
            "  }" +
            "  var origPadEnd = String.prototype.padEnd;" +
            "  if (typeof origPadEnd === 'function') {" +
            "    String.prototype.padEnd = function(targetLength, padString) {" +
            "      var s = String(this);" +
            "      var n = Number(targetLength);" +
            "      if (!isFinite(n) || n < 0) n = 0;" +
            "      n = Math.floor(n);" +
            "      if (n > maxStr) throw new RangeError('String.padEnd exceeds sandbox limit (' + maxStr + ')');" +
            "      var p = padString === undefined ? undefined : String(padString);" +
            "      return origPadEnd.call(s, n, p);" +
            "    };" +
            "  }" +
            "  var origJoin = OrigArray.prototype.join;" +
            "  if (typeof origJoin === 'function') {" +
            "    OrigArray.prototype.join = function(sep) {" +
            "      var len = this.length >>> 0;" +
            "      if (len > maxArr) throw new RangeError('Array.join length exceeds sandbox limit (' + maxArr + ')');" +
            "      var sepStr = (sep === undefined) ? ',' : String(sep);" +
            "      var est = len > 0 ? (len - 1) * sepStr.length : 0;" +
            "      if (est > maxStr) throw new RangeError('Array.join size exceeds sandbox limit (' + maxStr + ')');" +
            "      var parts = new OrigArray(len);" +
            "      for (var i = 0; i < len; i++) {" +
            "        var v = this[i];" +
            "        if (v === null || v === undefined) {" +
            "          parts[i] = '';" +
            "        } else {" +
            "          var sv = String(v);" +
            "          est += sv.length;" +
            "          if (est > maxStr) throw new RangeError('Array.join size exceeds sandbox limit (' + maxStr + ')');" +
            "          parts[i] = sv;" +
            "        }" +
            "      }" +
            "      return origJoin.call(parts, sepStr);" +
            "    };" +
            "  }" +
            "  var origFill = OrigArray.prototype.fill;" +
            "  if (typeof origFill === 'function') {" +
            "    OrigArray.prototype.fill = function(value, start, end) {" +
            "      var len = this.length >>> 0;" +
            "      if (len > maxArr) throw new RangeError('Array.fill length exceeds sandbox limit (' + maxArr + ')');" +
            "      return origFill.call(this, value, start, end);" +
            "    };" +
            "  }" +
            "  function SafeArray() {" +
            "    if (arguments.length === 1 && typeof arguments[0] === 'number') {" +
            "      var n = arguments[0];" +
            "      if (!isFinite(n) || n < 0 || Math.floor(n) !== n || n > maxArr) {" +
            "        throw new RangeError('Array length exceeds sandbox limit (' + maxArr + ')');" +
            "      }" +
            "      return new OrigArray(n);" +
            "    }" +
            "    var out = new OrigArray();" +
            "    for (var i = 0; i < arguments.length; i++) out.push(arguments[i]);" +
            "    return out;" +
            "  }" +
            "  SafeArray.prototype = OrigArray.prototype;" +
            "  if (typeof OrigArray.isArray === 'function') SafeArray.isArray = OrigArray.isArray;" +
            "  if (typeof OrigArray.from === 'function') {" +
            "    var origFrom = OrigArray.from;" +
            "    SafeArray.from = function(src, mapFn, thisArg) {" +
            "      if (src !== null && src !== undefined) {" +
            "        var rawLen = Number(src.length);" +
            "        if (isFinite(rawLen) && rawLen > maxArr) {" +
            "          throw new RangeError('Array.from length exceeds sandbox limit (' + maxArr + ')');" +
            "        }" +
            "      }" +
            "      return origFrom.call(OrigArray, src, mapFn, thisArg);" +
            "    };" +
            "  }" +
            "  if (typeof OrigArray.of === 'function') SafeArray.of = OrigArray.of;" +
            "  OrigArray.prototype.constructor = SafeArray;" +
            "  this.Array = SafeArray;" +
            "})(" + MAX_SANDBOX_STRING_LEN + "," + MAX_SANDBOX_ARRAY_LEN + ");";

    static void installMemoryGuards(Context cx, Scriptable scope) {
        cx.evaluateString(scope, MEMORY_GUARD_JS, "<minefriend:memory_guards>", 1, null);
    }

    static TimedQueryContext enterSafeContext(int budgetMs) {
        TimedQueryContext cx = (TimedQueryContext) TIMED_QUERY_FACTORY.enterContext();
        cx.budgetMs = Math.max(10, budgetMs);
        cx.hasDeadline = true;
        cx.deadlineNs = System.nanoTime() + (long) cx.budgetMs * 1_000_000L;
        return cx;
    }

    static TimedQueryContext enterExplicitContext(int budgetMs, long startNs) {
        TimedQueryContext cx = (TimedQueryContext) TIMED_QUERY_FACTORY.enterContext();
        cx.budgetMs = budgetMs;
        cx.hasDeadline = true;
        cx.deadlineNs = startNs + (long) budgetMs * 1_000_000L;
        return cx;
    }

    static void retargetDeadline(Context cx, int budgetMs, long deadlineNs) {
        if (cx instanceof TimedQueryContext tc) {
            tc.budgetMs = Math.max(1, budgetMs);
            tc.hasDeadline = true;
            tc.deadlineNs = deadlineNs;
        }
    }

    static long getRemainingBudgetNs() {
        Context cx = Context.getCurrentContext();
        if (cx instanceof TimedQueryContext tc && tc.hasDeadline) {
            return Math.max(0L, tc.deadlineNs - System.nanoTime());
        }
        return Long.MAX_VALUE;
    }

    static boolean isCurrentDeadlineExceeded() {
        Context cx = Context.getCurrentContext();
        return cx instanceof TimedQueryContext tc && tc.hasDeadline && (System.nanoTime() - tc.deadlineNs) >= 0L;
    }

    static void throwIfDeadlineExceeded() {
        Context cx = Context.getCurrentContext();
        if (cx instanceof TimedQueryContext tc && tc.hasDeadline && (System.nanoTime() - tc.deadlineNs) >= 0L) {
            throw new QueryTimeoutError("JS execution timed out after " + tc.budgetMs + "ms");
        }
    }

    static JsonElement rhinoToJsonElement(Object val, int depth, int[] nodeBudget) {
        if (nodeBudget[0]-- <= 0) {
            return new JsonPrimitive("[node_budget_exceeded]");
        }
        if (depth > 8) {
            return new JsonPrimitive("[max_depth]");
        }
        if (val == null || val == Undefined.instance || val == Undefined.SCRIPTABLE_UNDEFINED || val == Scriptable.NOT_FOUND) {
            return JsonNull.INSTANCE;
        }
        if (val instanceof Wrapper w && !(val instanceof NativeJavaArray)) {
            return rhinoToJsonElement(w.unwrap(), depth, nodeBudget);
        }
        if (val instanceof NativeJavaArray nja) {
            return rhinoToJsonElement(nja.unwrap(), depth, nodeBudget);
        }
        if (val instanceof Boolean b) {
            return new JsonPrimitive(b);
        }
        if (val instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return JsonNull.INSTANCE;
            }
            if (val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte) {
                return new JsonPrimitive(n.longValue());
            }
            if (Math.rint(d) == d && Math.abs(d) <= 9_007_199_254_740_991.0) {
                return new JsonPrimitive((long) d);
            }
            return new JsonPrimitive(d);
        }
        if (val instanceof CharSequence cs) {
            return new JsonPrimitive(cs.toString());
        }
        if (val instanceof NativeArray arr) {
            JsonArray ja = new JsonArray();
            long len = Math.min(arr.getLength(), 512L);
            for (int i = 0; i < len && nodeBudget[0] > 0; i++) {
                Object item = ScriptableObject.getProperty(arr, i);
                ja.add(rhinoToJsonElement(item, depth + 1, nodeBudget));
            }
            return ja;
        }
        if (val.getClass().isArray()) {
            JsonArray ja = new JsonArray();
            int len = Math.min(Array.getLength(val), 512);
            for (int i = 0; i < len && nodeBudget[0] > 0; i++) {
                ja.add(rhinoToJsonElement(Array.get(val, i), depth + 1, nodeBudget));
            }
            return ja;
        }
        if (val instanceof Collection<?> col) {
            JsonArray ja = new JsonArray();
            int count = 0;
            for (Object item : col) {
                if (count++ >= 512 || nodeBudget[0] <= 0) break;
                ja.add(rhinoToJsonElement(item, depth + 1, nodeBudget));
            }
            return ja;
        }
        if (val instanceof Map<?, ?> map) {
            JsonObject jo = new JsonObject();
            int count = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (count++ >= 256 || nodeBudget[0] <= 0) break;
                jo.add(String.valueOf(e.getKey()), rhinoToJsonElement(e.getValue(), depth + 1, nodeBudget));
            }
            return jo;
        }
        if (val instanceof Scriptable sc) {
            JsonObject jo = new JsonObject();
            Object[] ids = sc.getIds();
            for (Object rawId : ids) {
                if (jo.size() >= 256 || nodeBudget[0] <= 0) break;
                String propKey;
                Object propVal;
                if (rawId instanceof Number numIdx) {
                    int idx = numIdx.intValue();
                    propKey = String.valueOf(idx);
                    propVal = sc.get(idx, sc);
                } else {
                    propKey = String.valueOf(rawId);
                    propVal = sc.get(propKey, sc);
                }
                if (propVal instanceof Function) continue;
                jo.add(propKey, rhinoToJsonElement(propVal, depth + 1, nodeBudget));
            }
            return jo;
        }
        if (val.getClass().getName().startsWith("net.minecraft.")) {
            return new JsonPrimitive(val.toString());
        }
        Field[] fields = val.getClass().getFields();
        if (fields.length > 0) {
            JsonObject jo = new JsonObject();
            int count = 0;
            for (Field f : fields) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if ("raw".equals(f.getName())) continue;
                if (count++ >= 64 || nodeBudget[0] <= 0) break;
                try {
                    jo.add(f.getName(), rhinoToJsonElement(f.get(val), depth + 1, nodeBudget));
                } catch (IllegalAccessException ignored) {
                }
            }
            if (jo.size() > 0) {
                return jo;
            }
        }
        return new JsonPrimitive(String.valueOf(val));
    }

    static String truncateUtf8(String s, int maxBytes) {
        if (s == null) return "";
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        if (raw.length <= maxBytes) return s;
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int cpLen = Character.charCount(cp);
            byte[] b = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
            if (used + b.length > maxBytes) break;
            sb.appendCodePoint(cp);
            used += b.length;
            i += cpLen;
        }
        return sb.toString();
    }

    /**
     * Replaces top-level/block ES6 {@code const} and {@code let} declarations with {@code var} outside
     * string literals, template literals, comments, and regex literals.
     */
    static String normalizeConstLetOutsideStrings(String code) {
        if (code == null || code.isEmpty()) return "";
        StringBuilder out = new StringBuilder(code.length());
        int n = code.length();
        int i = 0;
        boolean canStartRegex = true;

        while (i < n) {
            char c = code.charAt(i);

            // Line comment //
            if (c == '/' && i + 1 < n && code.charAt(i + 1) == '/') {
                int end = i + 2;
                while (end < n && code.charAt(end) != '\n') end++;
                out.append(code, i, end);
                i = end;
                continue;
            }

            // Block comment /* ... */
            if (c == '/' && i + 1 < n && code.charAt(i + 1) == '*') {
                int end = code.indexOf("*/", i + 2);
                end = (end < 0) ? n : end + 2;
                out.append(code, i, end);
                i = end;
                continue;
            }

            // Regex literal /.../[flags]
            if (c == '/' && canStartRegex) {
                int j = i + 1;
                boolean inCharClass = false;
                boolean closed = false;
                while (j < n) {
                    char rc = code.charAt(j);
                    if (rc == '\n' || rc == '\r') {
                        break;
                    }
                    if (rc == '\\') {
                        if (j + 1 < n && code.charAt(j + 1) != '\n' && code.charAt(j + 1) != '\r') {
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    if (rc == '[' && !inCharClass) {
                        inCharClass = true;
                    } else if (rc == ']' && inCharClass) {
                        inCharClass = false;
                    } else if (rc == '/' && !inCharClass) {
                        closed = true;
                        j++;
                        break;
                    }
                    j++;
                }
                if (closed) {
                    while (j < n && ((code.charAt(j) >= 'a' && code.charAt(j) <= 'z')
                            || (code.charAt(j) >= 'A' && code.charAt(j) <= 'Z'))) {
                        j++;
                    }
                    out.append(code, i, j);
                    i = j;
                    canStartRegex = false;
                    continue;
                }
            }

            // String or template literals '...', "...", `...`
            if (c == '\'' || c == '"' || c == '`') {
                char quote = c;
                out.append(c);
                i++;
                while (i < n) {
                    char sc = code.charAt(i);
                    out.append(sc);
                    if (sc == '\\' && i + 1 < n) {
                        i++;
                        out.append(code.charAt(i));
                    } else if (sc == quote) {
                        i++;
                        break;
                    }
                    i++;
                }
                canStartRegex = false;
                continue;
            }

            // Identifier token check
            if (isJsIdentStart(c)) {
                int start = i;
                while (i < n && isJsIdentPart(code.charAt(i))) {
                    i++;
                }
                String word = code.substring(start, i);
                if (("const".equals(word) || "let".equals(word)) && !isMemberOrObjectKey(code, start, i)) {
                    out.append("var");
                    canStartRegex = false;
                } else {
                    out.append(word);
                    canStartRegex = !isMemberAccess(code, start) && REGEX_PREFIX_KEYWORDS.contains(word);
                }
                continue;
            }

            // Number literal
            if (c >= '0' && c <= '9') {
                int start = i;
                while (i < n && (isJsIdentPart(code.charAt(i)) || code.charAt(i) == '.')) {
                    i++;
                }
                out.append(code, start, i);
                canStartRegex = false;
                continue;
            }

            if ((c == '+' || c == '-') && i + 1 < n && code.charAt(i + 1) == c) {
                out.append(c).append(c);
                i += 2;
                canStartRegex = false;
                continue;
            }

            out.append(c);
            i++;
            if (!Character.isWhitespace(c)) {
                canStartRegex = (c == '(' || c == '[' || c == '{' || c == '}'
                        || c == ',' || c == ';' || c == ':' || c == '?'
                        || c == '!' || c == '~' || c == '+' || c == '-'
                        || c == '*' || c == '%' || c == '=' || c == '<'
                        || c == '>' || c == '&' || c == '|' || c == '^' || c == '/');
            }
        }
        return out.toString();
    }

    private static boolean isMemberAccess(String code, int start) {
        int p = start - 1;
        while (p >= 0 && Character.isWhitespace(code.charAt(p))) p--;
        return p >= 0 && code.charAt(p) == '.';
    }

    private static boolean isMemberOrObjectKey(String code, int start, int end) {
        if (isMemberAccess(code, start)) {
            return true;
        }
        int q = end;
        while (q < code.length() && Character.isWhitespace(code.charAt(q))) q++;
        return q < code.length() && code.charAt(q) == ':';
    }

    private static boolean isJsIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == '$';
    }

    private static boolean isJsIdentPart(char c) {
        return isJsIdentStart(c) || (c >= '0' && c <= '9');
    }
}
