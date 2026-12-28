(function () {
    "use strict";
    const p = window.tvportProgram;
    const mount = document.getElementById("app");
    const own = (o, k) => o != null && Object.prototype.hasOwnProperty.call(o, k);
    const fail = message => { throw new Error(message); };
    const limits = { steps: 100000, depth: 64, registers: 512, array: 16384, totalArray: 1000000, text: 65536, totalText: 16000000, nodes: 1024, objects: 16384 };
    const methods = p && p.methods;
    const statics = Object.assign(Object.create(null), p && p.statics);
    // The compiler supplies both application and framework ancestry for virtual dispatch.
    const parent = Object.assign(Object.create(null), p && p.parents);
    const interfaces = Object.assign(Object.create(null), p && p.interfaces);
    const numberBits = new DataView(new ArrayBuffer(4));
    const float = bits => { numberBits.setInt32(0, bits); return numberBits.getFloat32(0); };
    const bits = n => { numberBits.setFloat32(0, n); return numberBits.getInt32(0); };
    const nil = value => value === 0 || value === null || value === undefined;
    let textUnits = 0, arraySlots = 0;
    const text = value => {
        if (typeof value !== "string") fail("Expected string");
        if (value.length > limits.text) fail("String limit exceeded");
        textUnits += value.length;
        if (textUnits > limits.totalText) fail("Total string limit exceeded");
        return value;
    };
    const i32 = v => {
        if (!Number.isInteger(v)) fail("Expected integer");
        return v | 0;
    };
    let remaining, depth = 0, nodes = 0, objects = 0, stopped = false, content = null, activity;
    const classState = Object.create(null);
    function initialize(type) {
        const status = classState[type];
        if (status === "initialized" || status === "initializing") return;
        if (status === "failed") fail("Class initialization previously failed: " + type);
        if (depth >= limits.depth) fail("Recursion limit exceeded during class initialization");
        if (--remaining < 0) fail("Instruction limit exceeded during class initialization");
        classState[type] = "initializing";
        depth++;
        try {
            if (own(parent, type)) initialize(parent[type]);
            const initializer = type + "-><clinit>()V";
            if (own(methods, initializer)) run(initializer, []);
            classState[type] = "initialized";
        } catch (error) {
            classState[type] = "failed";
            throw error;
        } finally { depth--; }
    }
    function ownerOf(key) {
        const end = key.indexOf("->");
        if (end < 0) fail("Invalid member key");
        return key.slice(0, end);
    }
    function object(type) {
        if (++objects > limits.objects) fail("Object limit exceeded");
        return { type, fields: Object.create(null) };
    }
    function ref(o) {
        if (!o || typeof o !== "object" || !o.fields) fail("Null or invalid object reference");
        return o;
    }
    function ancestry(type, wanted) {
        if (type === wanted || wanted === "Ljava/lang/Object;") return true;
        let dimensions = 0;
        while (type.startsWith("[") && wanted.startsWith("[")) {
            if (++dimensions > limits.depth) fail("Array type depth limit exceeded");
            type = type.slice(1);
            wanted = wanted.slice(1);
            if (type === wanted) return true;
        }
        if (type.startsWith("[")) return ["Ljava/lang/Object;", "Ljava/lang/Cloneable;", "Ljava/io/Serializable;"].includes(wanted);
        if (!type.startsWith("L") || !wanted.startsWith("L")) return false;
        if (wanted === "Ljava/lang/Object;") return true;
        const seen = new Set([type]), pending = [type];
        while (pending.length) {
            const next = pending.pop();
            if (next === wanted) return true;
            const direct = own(interfaces, next) ? interfaces[next] : [];
            if (!Array.isArray(direct) || direct.length > 512) fail("Invalid interface graph");
            for (const candidate of direct.concat(own(parent, next) ? [parent[next]] : [])) {
                if (--remaining < 0) fail("Instruction limit exceeded during type check");
                if (!seen.has(candidate)) {
                    if (seen.size >= 512) fail("Type graph limit exceeded");
                    seen.add(candidate);
                    pending.push(candidate);
                }
            }
        }
        return false;
    }
    function instance(v, type) {
        if (nil(v)) return false;
        if (typeof v === "string") return ["Ljava/lang/String;", "Ljava/lang/Object;", "Ljava/lang/CharSequence;", "Landroid/text/Editable;"].includes(type);
        return ancestry(ref(v).type, type);
    }
    function method(type, signature) {
        for (let i = 0; type && i < limits.depth; i++, type = parent[type]) {
            const key = type + "->" + signature;
            if (own(methods, key)) return key;
        }
        return null;
    }
    function callback(receiver, signature, args, optional) {
        if (nil(receiver)) return 0;
        const key = method(ref(receiver).type, signature);
        if (!key) {
            if (optional) return 0;
            fail("Missing callback " + signature);
        }
        return run(key, [receiver].concat(args));
    }
    function event(fn) {
        if (stopped) return;
        remaining = limits.steps;
        try { return fn(); }
        catch (error) {
            stopped = true;
            const status = document.createElement("div");
            status.setAttribute("role", "alert");
            status.style.cssText = "position:fixed;inset:0;background:#181818;color:white;padding:2em;z-index:2147483647;white-space:pre-wrap;";
            status.textContent = "Android runtime error: " + String(error.message).slice(0, 1000);
            document.body.appendChild(status);
            console.error(error);
        }
    }

    function parseColor(value) {
        const named = { black: "#000000", white: "#ffffff", red: "#ff0000", green: "#00ff00",
            blue: "#0000ff", yellow: "#ffff00", cyan: "#00ffff", magenta: "#ff00ff",
            gray: "#888888", grey: "#888888", darkgray: "#444444", darkgrey: "#444444",
            lightgray: "#cccccc", lightgrey: "#cccccc", aqua: "#00ffff", fuchsia: "#ff00ff",
            lime: "#00ff00", maroon: "#800000", navy: "#000080", olive: "#808000",
            purple: "#800080", silver: "#c0c0c0", teal: "#008080", transparent: "#00000000" };
        if (typeof value === "number") return i32(value);
        value = text(value).toLowerCase();
        if (own(named, value)) value = named[value];
        if (/^#[0-9a-f]{6}$/.test(value)) value = "#ff" + value.slice(1);
        if (/^#[0-9a-f]{3,4}$/.test(value)) {
            const expanded = value.slice(1).split("").map(c => c + c).join("");
            value = "#" + (expanded.length === 6 ? "ff" : "") + expanded;
        }
        if (!/^#[0-9a-f]{8}$/.test(value)) fail("Unknown color " + value.slice(0, 80));
        return parseInt(value.slice(1), 16) | 0;
    }
    function cssColor(value) {
        return "rgba(" + ((value >>> 16) & 255) + "," + ((value >>> 8) & 255) + "," +
            (value & 255) + "," + ((value >>> 24) / 255) + ")";
    }
    function resource(id) {
        const key = String(i32(id) >>> 0);
        if (!own(p.strings, key)) fail("Missing resource " + key);
        return p.strings[key];
    }
    function resourceId(value) {
        if (typeof value === "number") return value | 0;
        if (typeof value !== "string") return 0;
        if (value === "@android:id/content") return 16908290;
        const s = value.replace(/^@\+?/, "");
        if (/^0x[0-9a-f]+$/i.test(s)) return parseInt(s, 16) | 0;
        if (/^\d+$/.test(s)) return Number(s) | 0;
        if (/^[0-9a-f]{8}$/i.test(s)) return parseInt(s, 16) | 0;
        for (const id of Object.keys(p.names || {})) if (p.names[id] === s) return Number(id) | 0;
        fail("Missing resource ID " + s.slice(0, 80));
    }
    function resolved(value) {
        return typeof value === "string" && value.startsWith("@") ? resource(resourceId(value)) : value;
    }
    function attr(attrs, key) {
        return own(attrs, key) ? attrs[key] : attrs["android:" + key];
    }
    function dimension(value, axis) {
        if (value === undefined) return "";
        value = resolved(value);
        if (value === "-1" || value === -1 || value === "match_parent" || value === "fill_parent") return "100%";
        if (value === "-2" || value === -2 || value === "wrap_content") return "auto";
        const s = String(value);
        if (/^-?\d+(?:\.\d+)?(?:dp|dip|sp|px)?$/.test(s)) return Math.max(0, Math.min(16384, parseFloat(s))) + "px";
        fail("Unsupported " + axis + " dimension " + s.slice(0, 80));
    }
    function bool(value) { return value === true || value === "true" || value === "1" || value === 1; }
    function gravity(style, value, layout) {
        const n = Number(value);
        const s = String(value);
        if (s.includes("center") || (n & 7) === 1) {
            if (layout) { style.justifySelf = "center"; style.alignSelf = "center"; }
            else style.textAlign = "center";
        }
        if (s.includes("right") || (n & 7) === 5) style.textAlign = "right";
    }
    function createView(o, tag, attrs) {
        if (++nodes > limits.nodes) fail("UI node limit exceeded");
        attrs = attrs || Object.create(null);
        let element;
        const groups = ["ViewGroup", "LinearLayout", "FrameLayout", "RelativeLayout"];
        if (!groups.concat(["View", "TextView", "Button", "EditText", "VideoView"]).includes(tag)) fail("Unsupported layout widget " + tag);
        element = document.createElement(tag === "Button" ? "button" : tag === "EditText" ? "input" : tag === "VideoView" ? "video" : "div");
        o.element = element;
        o.children = [];
        o.id = own(attrs, "id") || own(attrs, "android:id") ? resourceId(attr(attrs, "id")) : -1;
        o.visibility = 0;
        o.enabled = true;
        o.clickable = true;
        o.tag = tag;
        if (tag === "VideoView") {
            element.controls = true;
            element.preload = "metadata";
            element.tabIndex = 0;
            element.addEventListener("error", () => event(() => fail("Video playback failed")));
        }
        element.className = "android-" + tag;
        element.style.boxSizing = "border-box";
        const s = element.style;
        s.width = dimension(attr(attrs, "layout_width"), "width");
        s.height = dimension(attr(attrs, "layout_height"), "height");
        const weight = attr(attrs, "layout_weight");
        o.weight = weight === undefined ? 0 : Number(weight);
        if (!Number.isFinite(o.weight) || o.weight < 0) fail("Invalid layout weight");
        const orientation = attr(attrs, "orientation");
        if (tag === "LinearLayout") s.flexDirection = orientation === 1 || orientation === "1" || orientation === "vertical" ? "column" : "row";
        if (attr(attrs, "background") !== undefined) s.backgroundColor = cssColor(parseColor(resolved(attr(attrs, "background"))));
        if (attr(attrs, "textColor") !== undefined) s.color = cssColor(parseColor(resolved(attr(attrs, "textColor"))));
        if (attr(attrs, "textSize") !== undefined) s.fontSize = dimension(attr(attrs, "textSize"), "text size");
        if (attr(attrs, "text") !== undefined) setText(o, String(resolved(attr(attrs, "text"))));
        if (attr(attrs, "hint") !== undefined && tag === "EditText") element.placeholder = text(String(resolved(attr(attrs, "hint"))));
        if (attr(attrs, "gravity") !== undefined) gravity(s, attr(attrs, "gravity"), false);
        if (attr(attrs, "layout_gravity") !== undefined) gravity(s, attr(attrs, "layout_gravity"), true);
        for (const direction of ["", "Top", "Bottom", "Left", "Right"]) {
            for (const kind of ["padding", "layout_margin"]) {
                const v = attr(attrs, kind + direction);
                if (v !== undefined) s[(kind === "padding" ? "padding" : "margin") + direction] = dimension(v, kind);
            }
        }
        if (bool(attr(attrs, "clickable"))) element.tabIndex = 0;
        const xmlClick = attr(attrs, "onClick");
        if (xmlClick !== undefined) {
            if (!text(xmlClick) || /[\s();>]/.test(xmlClick)) fail("Invalid XML onClick handler");
            o.xmlClick = xmlClick + "(Landroid/view/View;)V";
            element.tabIndex = 0;
            if (tag !== "Button" && tag !== "EditText") element.setAttribute("role", "button");
        }
        const vis = attr(attrs, "visibility");
        if (vis !== undefined) setVisibility(o, vis === "gone" ? 8 : vis === "invisible" ? 4 : Number(vis) || 0);
        if (attr(attrs, "enabled") !== undefined) setEnabled(o, bool(attr(attrs, "enabled")));
        wireEvents(o);
        return o;
    }
    function view(v) {
        const o = ref(v);
        if (!o.element) fail("Expected View");
        return o;
    }
    function setText(v, value) {
        value = nil(value) ? "" : text(value);
        if (v.tag === "EditText") v.element.value = value;
        else { v.text = value; v.element.textContent = value || v.hint || ""; }
    }
    function setEnabled(v, enabled) {
        const e = v.element;
        if (v.enabled && !enabled) v.previousTabIndex = e.tabIndex;
        if (!v.enabled && enabled) e.tabIndex = v.previousTabIndex;
        v.enabled = enabled;
        e.disabled = !enabled;
        e.setAttribute("aria-disabled", enabled ? "false" : "true");
        if (!enabled) e.tabIndex = -1;
    }
    function focusable(v, enabled) {
        if (v.enabled) v.element.tabIndex = enabled ? 0 : -1;
        else v.previousTabIndex = enabled ? 0 : -1;
    }
    function setVisibility(v, value) {
        if (![0, 4, 8].includes(value)) fail("Invalid View visibility");
        v.visibility = value;
        v.element.style.display = value === 8 ? "none" : "";
        v.element.style.visibility = value === 4 ? "hidden" : "";
    }
    function applyWeight(group, child) {
        if (group.tag !== "LinearLayout" || !child.weight) return;
        const style = child.element.style;
        const vertical = group.element.style.flexDirection === "column";
        style.flexGrow = String(child.weight);
        style.flexBasis = (vertical ? style.height : style.width) || "auto";
        style.minWidth = "0";
        style.minHeight = "0";
    }
    function attach(group, child) {
        view(group); view(child);
        if (child.parent) fail("View already has a parent");
        for (let ancestor = group; ancestor; ancestor = ancestor.parent) if (ancestor === child) fail("Cyclic layout");
        if (!["LinearLayout", "FrameLayout", "RelativeLayout", "ViewGroup"].includes(group.tag)) fail("Not a ViewGroup");
        child.parent = group;
        group.children.push(child);
        group.element.appendChild(child.element);
        applyWeight(group, child);
    }
    function inflate(node, nesting) {
        if (!node || nesting >= limits.depth) fail("Invalid layout tree");
        const tag = text(node.tag).split(".").pop();
        const type = tag === "View" || tag === "ViewGroup" ? "Landroid/view/" + tag + ";" : "Landroid/widget/" + tag + ";";
        const v = createView(object(type), tag, node.attrs);
        for (const child of node.children || []) attach(v, inflate(child, nesting + 1));
        return v;
    }
    function find(v, id) {
        if (!v) return 0;
        const pending = [v];
        while (pending.length) {
            const item = pending.pop();
            if (item.id === id) return item;
            for (let j = item.children.length - 1; j >= 0; j--) pending.push(item.children[j]);
        }
        return 0;
    }
    function setContent(v) {
        if (typeof v === "number") {
            if (!own(p.layouts, v >>> 0)) fail("Missing layout " + (v >>> 0));
            v = inflate(p.layouts[v >>> 0], 0);
        }
        view(v);
        const decor = activity.decor;
        for (const child of decor.children) {
            child.parent = null;
            decor.element.removeChild(child.element);
        }
        decor.children = [];
        attach(decor, v);
        content = v;
        if (!v.element.style.width) v.element.style.width = "100%";
        if (!v.element.style.height) v.element.style.height = "100%";
        const first = Array.from(decor.element.querySelectorAll("button,input,[tabindex='0']")).find(e => !e.disabled && e.getClientRects().length);
        if (first) first.focus();
    }

    function motion(x, y, action, when) {
        const m = object("Landroid/view/MotionEvent;");
        Object.assign(m, { x, y, action, when });
        return m;
    }
    function gesture(g, m) {
        const listener = g.listener;
        if (m.action === 0) {
            g.start = m;
            return callback(listener, "onDown(Landroid/view/MotionEvent;)Z", [m], true);
        }
        if (m.action === 3) { g.start = null; return 0; }
        if (m.action !== 1 || !g.start) return 0;
        const start = g.start;
        g.start = null;
        const dx = m.x - start.x, dy = m.y - start.y;
        const elapsed = Math.max(1, m.when - start.when);
        if (Math.hypot(dx, dy) > 24) return callback(listener, "onFling(Landroid/view/MotionEvent;Landroid/view/MotionEvent;FF)Z",
            [start, m, bits(dx * 1000 / elapsed), bits(dy * 1000 / elapsed)], true);
        if (elapsed >= 500) {
            callback(listener, "onLongPress(Landroid/view/MotionEvent;)V", [m], true);
            return 1;
        }
        if (g.lastTap && m.when - g.lastTap < 300 && g.doubleListener) {
            g.lastTap = 0;
            return callback(g.doubleListener, "onDoubleTap(Landroid/view/MotionEvent;)Z", [m], true);
        }
        g.lastTap = m.when;
        return callback(listener, "onSingleTapUp(Landroid/view/MotionEvent;)Z", [m], true);
    }
    function hasClick(v) { return v.clickListener || v.xmlClick; }
    function click(v) {
        if (!v.enabled || !v.clickable) return 0;
        if (v.xmlClick) return callback(activity, v.xmlClick, [v], false);
        return callback(v.clickListener, "onClick(Landroid/view/View;)V", [v], true);
    }
    function touch(v, m) { if (!v.enabled) return 0; return callback(v.touchListener, "onTouch(Landroid/view/View;Landroid/view/MotionEvent;)Z", [v, m], true); }
    function wireEvents(v) {
        const e = v.element;
        let down = null, consumedClick = false;
        // Only the nearest interested view receives a pointer event.
        const interested = () => v.enabled && ((v.clickable && hasClick(v)) || v.touchListener || v.longListener);
        const nearest = target => {
            for (let n = target; n && n !== e; n = n.parentElement) if (n.tvportView && n.tvportView !== v && (n.tvportView.touchListener || hasClick(n.tvportView) || n.tvportView.longListener)) return false;
            return interested();
        };
        e.tvportView = v;
        e.addEventListener("pointerdown", ev => {
            if (!nearest(ev.target)) return;
            e.setPointerCapture(ev.pointerId);
            consumedClick = false;
            event(() => {
                const m = motion(ev.clientX, ev.clientY, 0, Date.now());
                down = m;
                if (touch(v, m)) consumedClick = true;
            });
        });
        e.addEventListener("pointerup", ev => {
            if (!down) return;
            event(() => {
                const m = motion(ev.clientX, ev.clientY, 1, Date.now());
                if (touch(v, m)) consumedClick = true;
                if (Math.hypot(m.x - down.x, m.y - down.y) > 24) consumedClick = true;
                else if (m.when - down.when >= 500 && callback(v.longListener, "onLongClick(Landroid/view/View;)Z", [v], true)) consumedClick = true;
                down = null;
            });
        });
        e.addEventListener("pointercancel", () => { down = null; consumedClick = true; });
        e.addEventListener("click", ev => {
            if (!nearest(ev.target)) return;
            ev.stopPropagation();
            if (!consumedClick) event(() => click(v));
            consumedClick = false;
        });
    }

    function printable(sign, v) {
        if (sign === "I") return String(i32(v));
        if (sign === "Z") return v ? "true" : "false";
        if (sign === "C") return String.fromCharCode(i32(v));
        if (sign === "F") return String(float(v));
        return nil(v) ? "null" : text(v);
    }
    const preferences = new Map();
    function preference(name, mode) {
        if (mode !== 0) fail("Only private preferences are supported");
        if (!/^[A-Za-z0-9._-]{1,256}$/.test(text(p.packageName))) fail("Invalid preferences package");
        if (text(name).length > 256) fail("Preferences name too long");
        const storageKey = "tvport:" + p.packageName + ":preferences:" + encodeURIComponent(name);
        if (!preferences.has(storageKey)) {
            if (preferences.size >= 64) fail("Preferences file limit exceeded");
            const values = Object.create(null);
            const stored = localStorage.getItem(storageKey);
            if (stored) {
                if (stored.length > limits.text) fail("Preferences size limit exceeded");
                const parsed = JSON.parse(stored);
                for (const k of Object.keys(parsed)) values[k] = parsed[k];
            }
            preferences.set(storageKey, Object.assign(object("Landroid/content/SharedPreferences;"), { storageKey, values }));
        }
        return preferences.get(storageKey);
    }
    function prefKey(value) {
        if (text(value).length > 256) fail("Preferences key too long");
        return value;
    }
    function readPreference(o, key, fallback, type) {
        const name = prefKey(key);
        if (!own(o.values, name)) return fallback;
        const value = o.values[name];
        if (!Array.isArray(value) || value[0] !== type) fail("Preferences value type mismatch");
        return value[1];
    }
    function putPreference(o, key, value) {
        const name = prefKey(key);
        if (!own(o.pending, name) && Object.keys(o.pending).length >= 256) fail("Preferences key limit exceeded");
        o.pending[name] = value;
        text(JSON.stringify(o.pending));
        return o;
    }
    function commitPreferences(editor) {
        const o = editor.prefs;
        const next = Object.assign(Object.create(null), o.values, editor.pending);
        for (const k of Object.keys(editor.pending)) if (editor.pending[k] === null) delete next[k];
        if (Object.keys(next).length > 256) fail("Preferences key limit exceeded");
        const data = text(JSON.stringify(next));
        try { localStorage.setItem(o.storageKey, data); }
        catch (error) { return 0; }
        o.values = next;
        editor.pending = Object.create(null);
        return 1;
    }
    let warnedScreen = false;
    function mediaSource(raw) {
        const input = text(raw);
        if (input.length > 4096) fail("Media path too long");
        const local = /^android\.resource:\/\/([^/]+)\/(\d+|raw\/[A-Za-z0-9_]+)$/.exec(input);
        if (local) {
            if (local[1] !== p.packageName || !own(p.media, local[2])) fail("Unknown packaged media resource");
            const path = text(p.media[local[2]]);
            if (!/^media\/\d+\.[a-z0-9]+$/i.test(path)) fail("Invalid packaged media path");
            return path;
        }
        let url;
        try { url = new URL(input); } catch (error) { fail("Invalid video URI"); }
        if (!/^https:\/\//i.test(input) || url.protocol !== "https:" || url.username || url.password) fail("Unsupported video URI");
        return url.href;
    }
    function play(v) {
        const result = v.element.play();
        if (result && result.catch) result.catch(error => {
            if (error.name === "NotAllowedError") {
                v.element.controls = true;
                v.element.focus();
            } else if (error.name !== "AbortError") event(() => fail("Video playback failed: " + error.name));
        });
    }
    function framework(key, args) {
        const split = key.indexOf("->");
        const owner = key.slice(0, split), sig = key.slice(split + 2);
        const o = args[0], a = args[1], b = args[2], c = args[3], d = args[4];
        if (owner === "Landroid/util/Log;" && sig === "d(Ljava/lang/String;Ljava/lang/String;)I") {
            console.debug(text(o).slice(0, 256), text(a).slice(0, 1024));
            return a.length;
        }
        if (owner === "Landroid/preference/PreferenceManager;" && sig === "getDefaultSharedPreferences(Landroid/content/Context;)Landroid/content/SharedPreferences;") {
            ref(o);
            return preference(p.packageName + "_preferences", 0);
        }
        if (owner === "Landroid/content/SharedPreferences;") {
            ref(o);
            switch (sig) {
                case "getInt(Ljava/lang/String;I)I": return readPreference(o, a, i32(b), "I");
                case "getString(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;": return readPreference(o, a, b, "S");
                case "getBoolean(Ljava/lang/String;Z)Z": return readPreference(o, a, b ? 1 : 0, "Z");
                case "edit()Landroid/content/SharedPreferences$Editor;":
                    return Object.assign(object("Landroid/content/SharedPreferences$Editor;"), { prefs: o, pending: Object.create(null) });
            }
        }
        if (owner === "Landroid/content/SharedPreferences$Editor;") {
            ref(o);
            switch (sig) {
                case "putInt(Ljava/lang/String;I)Landroid/content/SharedPreferences$Editor;":
                    return putPreference(o, a, ["I", i32(b)]);
                case "putBoolean(Ljava/lang/String;Z)Landroid/content/SharedPreferences$Editor;":
                    return putPreference(o, a, ["Z", b ? 1 : 0]);
                case "putString(Ljava/lang/String;Ljava/lang/String;)Landroid/content/SharedPreferences$Editor;":
                    return putPreference(o, a, nil(b) ? null : ["S", text(b)]);
                case "commit()Z": return commitPreferences(o);
                case "apply()V":
                    if (!commitPreferences(o)) fail("Could not save preferences");
                    return;
            }
        }
        if (owner === "Landroid/net/Uri;" && sig === "parse(Ljava/lang/String;)Landroid/net/Uri;") {
            return Object.assign(object(owner), { uri: text(o) });
        }
        if (owner === "Landroid/widget/MediaController;") {
            ref(o);
            if (sig === "<init>(Landroid/content/Context;)V") return;
            if (sig === "setAnchorView(Landroid/view/View;)V") { o.anchor = view(a); return; }
        }
        if (owner === "Landroid/widget/VideoView;" && sig !== "<init>(Landroid/content/Context;)V") {
            const v = view(o), e = v.element;
            switch (sig) {
                case "setVideoPath(Ljava/lang/String;)V": e.src = mediaSource(a); return;
                case "setVideoURI(Landroid/net/Uri;)V": e.src = mediaSource(ref(a).uri); return;
                case "start()V": play(v); return;
                case "pause()V": e.pause(); return;
                case "isPlaying()Z": return e.paused || e.ended || e.readyState < 2 ? 0 : 1;
                case "seekTo(I)V": e.currentTime = Math.max(0, i32(a)) / 1000; return;
                case "getDuration()I": return Number.isFinite(e.duration) ? Math.min(2147483647, Math.floor(e.duration * 1000)) : -1;
                case "getCurrentPosition()I": return Math.min(2147483647, Math.floor(e.currentTime * 1000));
                case "setMediaController(Landroid/widget/MediaController;)V":
                    v.controller = a; e.controls = !!a; return;
            }
        }
        if (owner === "Ljava/lang/Integer;") {
            if (sig === "toString(I)Ljava/lang/String;") return String(i32(o));
            if (sig === "parseInt(Ljava/lang/String;)I") {
                if (!/^[+-]?\d+$/.test(text(o))) fail("Invalid integer string");
                const n = Number(o);
                if (n < -2147483648 || n > 2147483647) fail("Integer overflow");
                return n | 0;
            }
        }
        if (owner === "Ljava/lang/Math;") {
            switch (sig) {
                case "abs(I)I": return Math.abs(i32(o)) | 0;
                case "abs(F)F": return bits(Math.abs(float(o)));
                case "max(II)I": return Math.max(i32(o), i32(a));
                case "min(II)I": return Math.min(i32(o), i32(a));
            }
        }
        if (owner === "Landroid/graphics/Color;") {
            if (sig === "parseColor(Ljava/lang/String;)I") return parseColor(o);
            if (sig === "rgb(III)I") return (255 << 24) | (o << 16) | (a << 8) | b;
            if (sig === "argb(IIII)I") return (o << 24) | (a << 16) | (b << 8) | c;
        }
        if (["Ljava/lang/String;", "Ljava/lang/CharSequence;", "Landroid/text/Editable;"].includes(owner)) {
            if (/^valueOf\([IZCF]\)Ljava\/lang\/String;$/.test(sig)) return printable(sig[8], o);
            if (sig === "length()I") return text(o).length;
            if (sig === "equals(Ljava/lang/Object;)Z") return text(o) === a ? 1 : 0;
            if (sig === "charAt(I)C") {
                if (a < 0 || a >= text(o).length) fail("String index out of bounds");
                return o.charCodeAt(a);
            }
            if (sig === "toString()Ljava/lang/String;") return text(o);
            if (sig === "concat(Ljava/lang/String;)Ljava/lang/String;") return text(text(o) + text(a));
        }
        if (owner === "Ljava/lang/StringBuilder;") {
            ref(o);
            if (sig === "<init>()V") { o.string = ""; return; }
            if (sig === "<init>(Ljava/lang/String;)V") { o.string = text(a); return; }
            if (sig === "toString()Ljava/lang/String;") return text(o.string);
            if (/^append\((I|Z|C|F|Ljava\/lang\/String;|Ljava\/lang\/CharSequence;)\)Ljava\/lang\/StringBuilder;$/.test(sig)) {
                o.string = text(o.string + printable(sig[7], a));
                return o;
            }
        }
        if (owner === "Ljava/lang/Object;" && sig === "<init>()V") { ref(o); return; }
        if (owner === "Landroid/app/Activity;" || owner === "Landroid/content/Context;") {
            ref(o);
            switch (sig) {
                case "<init>()V":
                case "onCreate(Landroid/os/Bundle;)V":
                case "onStart()V":
                case "onResume()V":
                case "onPause()V": return;
                case "finish()V": o.finished = true; o.decor.element.style.display = "none"; return;
                case "requestWindowFeature(I)Z": if (a !== 1) fail("Unsupported window feature"); return 1;
                case "getResources()Landroid/content/res/Resources;": return o.resources;
                case "getString(I)Ljava/lang/String;": return text(resource(a));
                case "getPackageName()Ljava/lang/String;": return text(p.packageName);
                case "getBaseContext()Landroid/content/Context;": return o;
                case "getPreferences(I)Landroid/content/SharedPreferences;": return preference(o.type.slice(o.type.lastIndexOf("/") + 1, -1), a);
                case "getSharedPreferences(Ljava/lang/String;I)Landroid/content/SharedPreferences;": return preference(a, b);
                case "getIntent()Landroid/content/Intent;": return o.intent;
                case "getWindow()Landroid/view/Window;": return o.window;
                case "getSystemService(Ljava/lang/String;)Ljava/lang/Object;":
                    if (a === "power") return object("Landroid/os/PowerManager;");
                    fail("Unsupported Android system service");
                    break;
                case "setContentView(I)V":
                case "setContentView(Landroid/view/View;)V": setContent(a); return;
                case "findViewById(I)Landroid/view/View;": return find(o.decor, a);
            }
        }
        if (owner === "Landroid/content/res/Resources;") {
            ref(o);
            if (sig === "getString(I)Ljava/lang/String;") return text(resource(a));
            if (sig === "getColor(I)I") return parseColor(resource(a));
        }
        if (owner === "Landroid/content/Intent;" && sig === "getExtras()Landroid/os/Bundle;") return ref(o).extras || 0;
        if (owner === "Landroid/os/Bundle;" && sig === "getString(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;") {
            ref(o);
            return b;
        }
        if (owner === "Landroid/view/Window;") {
            ref(o);
            // Logical window state only. webOS apps cannot change TV brightness, window type, or global power policy.
            switch (sig) {
                case "getAttributes()Landroid/view/WindowManager$LayoutParams;":
                    return Object.assign(object("Landroid/view/WindowManager$LayoutParams;"), { fields: Object.assign(Object.create(null), o.params.fields) });
                case "setAttributes(Landroid/view/WindowManager$LayoutParams;)V": o.params = ref(a); return;
                case "getDecorView()Landroid/view/View;": return activity.decor;
                case "addFlags(I)V": o.flags |= a; return;
                case "clearFlags(I)V": o.flags &= ~a; return;
                case "setFlags(II)V": o.flags = (o.flags & ~b) | (a & b); return;
            }
        }
        if (owner === "Landroid/os/PowerManager;" && sig === "newWakeLock(ILjava/lang/String;)Landroid/os/PowerManager$WakeLock;") {
            ref(o);
            // Token only; actual acquire/release are intentionally unsupported.
            return object("Landroid/os/PowerManager$WakeLock;");
        }
        if (owner === "Landroid/view/MotionEvent;") {
            ref(o);
            switch (sig) {
                case "getX()F": return bits(o.x);
                case "getY()F": return bits(o.y);
                case "getAction()I":
                case "getActionMasked()I": return o.action;
            }
        }
        if (owner === "Landroid/view/GestureDetector$SimpleOnGestureListener;" && sig === "<init>()V") { ref(o); return; }
        if (owner === "Landroid/view/GestureDetector;") {
            ref(o);
            if (sig === "<init>(Landroid/view/GestureDetector$OnGestureListener;)V") { o.listener = ref(a); o.doubleListener = a; return; }
            if (sig === "<init>(Landroid/content/Context;Landroid/view/GestureDetector$OnGestureListener;)V") { o.listener = ref(b); o.doubleListener = b; return; }
            if (sig === "setOnDoubleTapListener(Landroid/view/GestureDetector$OnDoubleTapListener;)V") { o.doubleListener = a; return; }
            if (sig === "onTouchEvent(Landroid/view/MotionEvent;)Z") return gesture(o, ref(a));
        }
        if (ancestry(owner, "Landroid/view/View;")) {
            if (sig === "<init>(Landroid/content/Context;)V") {
                const tag = owner.slice(owner.lastIndexOf("/") + 1, -1);
                createView(ref(o), tag);
                return;
            }
            const v = view(o), e = v.element;
            switch (sig) {
                case "setBackgroundColor(I)V": e.style.backgroundColor = cssColor(i32(a)); return;
                case "setId(I)V": v.id = i32(a); return;
                case "getId()I": return v.id;
                case "findViewById(I)Landroid/view/View;": return find(v, i32(a));
                case "setVisibility(I)V": setVisibility(v, a); return;
                case "getVisibility()I": return v.visibility;
                case "setOnClickListener(Landroid/view/View$OnClickListener;)V": v.xmlClick = null; v.clickListener = a; if (a) focusable(v, true); return;
                case "setOnLongClickListener(Landroid/view/View$OnLongClickListener;)V": v.longListener = a; if (a) focusable(v, true); return;
                case "setOnTouchListener(Landroid/view/View$OnTouchListener;)V": v.touchListener = a; if (a) focusable(v, true); return;
                case "setSystemUiVisibility(I)V": v.systemUi = i32(a); return;
                case "setEnabled(Z)V": setEnabled(v, !!a); return;
                case "setKeepScreenOn(Z)V":
                    if (a && !warnedScreen) { console.warn("Android keep-screen-on cannot control webOS power policy"); warnedScreen = true; }
                    return;
                case "setClickable(Z)V": v.clickable = !!a; focusable(v, !!a); return;
                case "setPadding(IIII)V": e.style.padding = [b, c, d, a].map(n => Math.max(0, i32(n)) + "px").join(" "); return;
                case "addView(Landroid/view/View;)V": attach(v, a); return;
                case "removeView(Landroid/view/View;)V":
                    if (view(a).parent === v) { v.children.splice(v.children.indexOf(a), 1); e.removeChild(a.element); a.parent = null; }
                    return;
                case "setOrientation(I)V":
                    e.style.flexDirection = a ? "column" : "row";
                    for (const child of v.children) applyWeight(v, child);
                    return;
                case "setText(I)V": setText(v, text(resource(a))); return;
                case "setText(Ljava/lang/CharSequence;)V": setText(v, a); return;
                case "getText()Ljava/lang/CharSequence;":
                case "getText()Landroid/text/Editable;": return text(v.tag === "EditText" ? e.value : v.text || "");
                case "setTextSize(F)V": e.style.fontSize = Math.max(0, Math.min(16384, float(a))) + "px"; return;
                case "setTextColor(I)V": e.style.color = cssColor(i32(a)); return;
                case "setGravity(I)V": gravity(e.style, a, false); return;
                case "setHint(Ljava/lang/CharSequence;)V":
                    v.hint = nil(a) ? "" : text(a);
                    if (v.tag === "EditText") e.placeholder = v.hint;
                    else if (!v.text) e.textContent = v.hint;
                    return;
            }
        }
        fail("Unsupported Android method " + key);
    }

    function staticValue(key) {
        if (own(statics, key)) return statics[key];
        const match = /\/R\$([^;]+);->([^:]+):I$/.exec(key);
        if (match) return resourceId("@" + match[1] + "/" + match[2]);
        return 0;
    }
    function integerOp(op, a, b) {
        a = i32(a); b = i32(b);
        switch (op) {
            case 0: return (a + b) | 0;
            case 1: return (a - b) | 0;
            case 2: return Math.imul(a, b);
            case 3: if (!b) fail("Division by zero"); return (a / b) | 0;
            case 4: if (!b) fail("Division by zero"); return (a % b) | 0;
            case 5: return a & b;
            case 6: return a | b;
            case 7: return a ^ b;
            case 8: return a << b;
            case 9: return a >> b;
            case 10: return (a >>> b) | 0;
            default: fail("Unsupported integer operator");
        }
    }
    function unary(op, v) {
        switch (op) {
            case 123: return -i32(v) | 0;
            case 124: return ~i32(v);
            case 127: return bits(-float(v));
            case 130: return bits(i32(v));
            case 135: { const n = float(v); return Number.isNaN(n) ? 0 : Math.max(-2147483648, Math.min(2147483647, n)) | 0; }
            case 141: return (v << 24) >> 24;
            case 142: return v & 65535;
            case 143: return (v << 16) >> 16;
            default: fail("Unsupported unary opcode " + op);
        }
    }
    function binary(op, a, b) {
        if (op >= 144 && op <= 154) return integerOp(op - 144, a, b);
        a = float(a); b = float(b);
        switch (op) {
            case 166: return bits(a + b);
            case 167: return bits(a - b);
            case 168: return bits(a * b);
            case 169: return bits(a / b);
            case 170: return bits(a % b);
            default: fail("Unsupported binary opcode " + op);
        }
    }
    function compare(op, a, b) {
        if (op === 50) return a === b || nil(a) && nil(b);
        if (op === 51) return !(a === b || nil(a) && nil(b));
        a = i32(a); b = i32(b);
        switch (op) {
            case 52: return a < b;
            case 53: return a >= b;
            case 54: return a > b;
            case 55: return a <= b;
            default: fail("Unsupported comparison");
        }
    }
    function array(type, length) {
        if (!type.startsWith("[") || !Number.isInteger(length) || length < 0 || length > limits.array) fail("Invalid array allocation");
        arraySlots += length;
        if (arraySlots > limits.totalArray) fail("Total array limit exceeded");
        const o = object(type);
        o.items = new Array(length).fill(0);
        return o;
    }
    function items(v) {
        const a = ref(v).items;
        if (!Array.isArray(a)) fail("Expected array");
        return a;
    }
    function narrowArray(op, value) {
        switch (op) {
            case 71: case 78: return i32(value) & 1;
            case 72: case 79: return (i32(value) << 24) >> 24;
            case 73: case 80: return i32(value) & 65535;
            case 74: case 81: return (i32(value) << 16) >> 16;
            default: return value;
        }
    }
    function run(key, arguments_) {
        if (depth >= limits.depth) fail("Recursion limit exceeded");
        depth++;
        try {
            const m = methods[key];
            if (!own(methods, key) || !m || !Array.isArray(m.code) || !Number.isInteger(m.regs) ||
                m.regs > limits.registers || m.regs < m.ins || m.ins !== arguments_.length) fail("Invalid method " + key);
            const r = new Array(m.regs).fill(0);
            for (let i = 0; i < arguments_.length; i++) r[m.regs - m.ins + i] = arguments_[i];
            const reg = i => {
                if (!Number.isInteger(i) || i < 0 || i >= r.length) fail("Invalid register in " + key);
                return i;
            };
            const get = i => r[reg(i)];
            const put = (i, v) => { r[reg(i)] = v === undefined ? 0 : v; };
            let pc = 0, result = 0;
            const branch = target => {
                if (!Number.isInteger(target) || target < 0 || target >= m.code.length) fail("Invalid branch");
                pc = target;
            };
            while (pc < m.code.length) {
                if (--remaining < 0) fail("Instruction limit exceeded");
                const [op, a, b, c, d] = m.code[pc++];
                switch (op) {
                    case 0: break;
                    case 1: put(a, get(b)); break;
                    case 10: put(a, result); break;
                    case 14: return 0;
                    case 15: return get(a);
                    case 18: put(a, i32(b)); break;
                    case 26: put(a, text(b)); break;
                    case 31: if (!nil(get(a)) && !instance(get(a), b)) fail("Invalid cast to " + b); break;
                    case 32: put(a, instance(get(b), c) ? 1 : 0); break;
                    case 33: put(a, items(get(b)).length); break;
                    case 34: initialize(text(b)); put(a, object(b)); break;
                    case 35: put(a, array(c, get(b))); break;
                    case 36: result = array(a, b.length); result.items = b.map(get); break;
                    case 38: {
                        const list = items(get(a));
                        if (!Array.isArray(b) || b.length > list.length) fail("Invalid array data");
                        for (let j = 0; j < b.length; j++) list[j] = i32(b[j]);
                        break;
                    }
                    case 40: branch(a); break;
                    case 43: if (own(b, get(a))) branch(b[get(a)]); break;
                    case 45:
                    case 46: {
                        const x = float(get(b)), y = float(get(c));
                        put(a, Number.isNaN(x) || Number.isNaN(y) ? (op === 45 ? -1 : 1) : x === y ? 0 : x < y ? -1 : 1);
                        break;
                    }
                    case 110: case 111: case 112: case 113: case 114: {
                        let target = a;
                        if (op === 113) initialize(ownerOf(target));
                        const values = b.map(get);
                        if ((op === 110 || op === 114) && own(methods, target) && !nil(values[0])) {
                            target = method(ref(values[0]).type, target.slice(target.indexOf("->") + 2)) || target;
                        } else if (op === 110 || op === 114) {
                            if (values[0] && values[0].fields) target = method(values[0].type, target.slice(target.indexOf("->") + 2)) || target;
                        }
                        result = own(methods, target) ? run(target, values) : framework(target, values);
                        break;
                    }
                    default:
                        if (op >= 50 && op <= 55) { if (compare(op, get(a), get(b))) branch(c); }
                        else if (op >= 56 && op <= 61) { if (compare(op - 6, get(a), 0)) branch(b); }
                        else if (op >= 68 && op <= 81) {
                            const list = items(get(b)), index = i32(get(c));
                            if (index < 0 || index >= list.length) fail("Array index out of bounds");
                            if (op <= 74) put(a, narrowArray(op, list[index])); else list[index] = narrowArray(op, get(a));
                        } else if (op >= 82 && op <= 95) {
                            const fields = ref(get(b)).fields;
                            if (op <= 88) put(a, own(fields, c) ? fields[c] : 0); else fields[c] = get(a);
                        } else if (op >= 96 && op <= 109) {
                            initialize(ownerOf(b));
                            if (op <= 102) put(a, staticValue(b)); else statics[b] = get(a);
                        } else if (op >= 123 && op <= 143) put(a, unary(op, get(b)));
                        else if (op >= 144 && op <= 175) put(a, binary(op, get(b), get(c)));
                        else if (op >= 216 && op <= 226) {
                            if (op === 217) put(a, integerOp(1, c, get(b)));
                            else put(a, integerOp(op - 216, get(b), c));
                        } else fail("Unsupported opcode " + op + " in " + key);
                }
            }
            fail("Missing return in " + key);
        } finally { depth--; }
    }

    function keyboard(ev) {
        const arrows = { ArrowLeft: [-240, 0], ArrowRight: [240, 0], ArrowUp: [0, -240], ArrowDown: [0, 240] };
        if (ev.target && ev.target.tagName === "INPUT") return;
        const focus = document.activeElement;
        const selected = focus && focus.tvportView;
        const target = selected || content;
        if (!target) return;
        const video = target.tag === "VideoView" ? target : null;
        if (video && (["Enter", "MediaPlayPause", "MediaPlay", "MediaPause", "MediaStop"].includes(ev.key) ||
            [13, 415, 19, 413].includes(ev.keyCode))) {
            ev.preventDefault();
            event(() => {
                if (ev.key === "MediaPause" || ev.keyCode === 19 || ev.key === "MediaStop" || ev.keyCode === 413) video.element.pause();
                else if (ev.key === "MediaPlay" || ev.keyCode === 415 || video.element.paused) play(video);
                else video.element.pause();
            });
            return;
        }
        if ((ev.key === "Enter" || ev.keyCode === 13) && target.enabled && (hasClick(target) || target.touchListener)) {
            ev.preventDefault();
            event(() => {
                const now = Date.now();
                const handled = touch(target, motion(0, 0, 0, now)) | touch(target, motion(0, 0, 1, now + 50));
                if (!handled) click(target);
            });
        } else if (own(arrows, ev.key)) {
            ev.preventDefault();
            if (target.enabled && target.touchListener) event(() => {
                const [dx, dy] = arrows[ev.key], now = Date.now();
                touch(target, motion(0, 0, 0, now));
                touch(target, motion(dx, dy, 1, now + 100));
            });
            else {
                const candidates = Array.from(mount.querySelectorAll("button,input,[tabindex='0']")).filter(e => !e.disabled && e.getClientRects().length);
                if (candidates.length) {
                    const offset = ev.key === "ArrowLeft" || ev.key === "ArrowUp" ? -1 : 1;
                    candidates[(candidates.indexOf(focus) + offset + candidates.length) % candidates.length].focus();
                }
            }
        }
    }

    event(() => {
        if (!p || !mount || typeof p.entry !== "string" || !methods) fail("Missing Android program");
        const style = document.createElement("style");
        style.textContent = "html,body,#app{margin:0;width:100%;height:100%;overflow:hidden;background:#000;color:#fff;font:24px sans-serif}" +
            ".android-FrameLayout,.android-RelativeLayout,.android-ViewGroup{display:grid;min-width:0;min-height:0}" +
            ".android-FrameLayout>*,.android-RelativeLayout>*,.android-ViewGroup>*{grid-area:1/1;min-width:0}" +
            ".android-LinearLayout{display:flex;min-width:0;min-height:0}.android-TextView{white-space:pre-wrap}" +
            ".android-Button,.android-EditText{font:inherit;padding:.45em;color:#111;max-width:100%}" +
            "button:focus-visible,input:focus-visible,video:focus-visible,.android-TextView:focus-visible{outline:3px solid #68b7ff;outline-offset:-3px}";
        document.head.appendChild(style);
        initialize(p.entry);
        activity = object(p.entry);
        activity.decor = createView(object("Landroid/widget/FrameLayout;"), "FrameLayout");
        activity.decor.id = 16908290;
        activity.decor.element.style.width = "100%";
        activity.decor.element.style.height = "100%";
        mount.appendChild(activity.decor.element);
        activity.resources = object("Landroid/content/res/Resources;");
        activity.intent = object("Landroid/content/Intent;");
        activity.window = object("Landroid/view/Window;");
        activity.window.flags = 0;
        activity.window.params = object("Landroid/view/WindowManager$LayoutParams;");
        activity.window.params.fields["Landroid/view/WindowManager$LayoutParams;->screenBrightness:F"] = bits(-1);
        const constructor = p.entry + "-><init>()V";
        if (own(methods, constructor)) run(constructor, [activity]);
        callback(activity, "onCreate(Landroid/os/Bundle;)V", [0], false);
        callback(activity, "onStart()V", [], true);
        callback(activity, "onResume()V", [], true);
        if (!content) fail("Activity did not set a content view");
        document.addEventListener("keydown", keyboard);
        document.addEventListener("visibilitychange", () => {
            if (document.hidden && !activity.finished) event(() => callback(activity, "onPause()V", [], true));
            else if (!document.hidden && !activity.finished) event(() => callback(activity, "onResume()V", [], true));
        });
    });
}());
