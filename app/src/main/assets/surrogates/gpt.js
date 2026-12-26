// VireoBrowserTV surrogate for a blocked Google Publisher Tag. It answers as the library does when
// no advertisement is available: slots exist, displaying one reports an empty result, and queued
// googletag.cmd callbacks run. Pages that wait for that answer continue; calls that are not
// modelled return an inert chain.
(function () {
    'use strict';
    var chain = new Proxy(function () {}, {
        get: function (target, property) {
            if (property === 'then') return undefined;
            if (property === Symbol.toPrimitive || property === 'toString') return function () { return ''; };
            if (property === 'length') return 0;
            return chain;
        },
        apply: function () { return chain; }
    });
    // Known members first, the chain for the rest.
    function api(members) {
        return new Proxy(members, {
            get: function (target, property) {
                if (property in target || typeof property === 'symbol' || property === 'then') return target[property];
                return chain;
            }
        });
    }
    function run(fn, argument) { if (typeof fn === 'function') { try { fn(argument); } catch (_) {} } }
    function enumeration(names) {
        Object.keys(names).forEach(function (name) { names[names[name]] = name; });
        return names;
    }
    function targeting(owner) {
        var values = {};
        return {
            setTargeting: function (key, value) { values[key] = [].concat(value).map(String); return owner(); },
            clearTargeting: function (key) { if (key === undefined) values = {}; else delete values[key]; return owner(); },
            getTargeting: function (key) { return (values[key] || []).slice(); },
            getTargetingKeys: function () { return Object.keys(values); }
        };
    }

    var googletag = window.googletag || {};
    var queued = googletag.cmd;
    var slots = [], listeners = {}, counts = {}, loadOnDisplay = true;

    function createSlot(path, id) {
        var members = targeting(function () { return slot; });
        members.addService = function () { return slot; };
        members.getAdUnitPath = function () { return path; };
        members.getSlotElementId = function () { return id; };
        members.getResponseInformation = function () { return null; };
        var slot = api(members);
        slots.push(slot);
        return slot;
    }
    function defineSlot(path, size, id) {
        if (typeof path !== 'string' || !path) return null;
        var count = counts[path] || 0;
        id = id || 'gpt_unit_' + path + '_' + count;
        if (slots.some(function (slot) { return slot.getSlotElementId() === id; })) return null;
        counts[path] = count + 1;
        return createSlot(path, id);
    }
    function emit(type, event) {
        (listeners[type] || []).slice().forEach(function (fn) { run(fn, event); });
    }
    function request(slot) {
        setTimeout(function () {
            if (slots.indexOf(slot) === -1) return;
            var event = { slot: slot, serviceName: 'publisher_ads', isEmpty: true, size: null, advertiserId: null,
                campaignId: null, creativeId: null, lineItemId: null, slotContentChanged: false };
            ['slotRequested', 'slotResponseReceived', 'slotRenderEnded'].forEach(function (type) { emit(type, event); });
        }, 1);
    }

    var members = targeting(function () { return pubads; });
    members.addEventListener = function (type, fn) {
        if (typeof fn === 'function') (listeners[type] = listeners[type] || []).push(fn);
        return pubads;
    };
    members.removeEventListener = function (type, fn) {
        var index = (listeners[type] || []).indexOf(fn);
        if (index !== -1) listeners[type].splice(index, 1);
        return index !== -1;
    };
    members.getSlots = function () { return slots.slice(); };
    members.getName = function () { return 'publisher_ads'; };
    members.disableInitialLoad = function () { loadOnDisplay = false; };
    members.isInitialLoadDisabled = function () { return !loadOnDisplay; };
    members.refresh = function (only) { (Array.isArray(only) ? only : slots.slice()).forEach(request); };
    var pubads = api(members);

    ['companionAds', 'content', 'enableServices', 'sizeMapping', 'setAdIframeTitle', 'openConsole',
        'disablePublisherConsole', 'setConfig', 'getConfig', 'secureSignalProviders'].forEach(function (name) {
        googletag[name] = chain;
    });
    googletag.pubads = function () { return pubads; };
    googletag.defineSlot = defineSlot;
    // Formats (anchors, interstitials, rewarded) are numbers. The library answers null where a page
    // does not support the format, and pages have to handle that.
    googletag.defineOutOfPageSlot = function (path, target) {
        return typeof target === 'number' ? null : defineSlot(path, null, target);
    };
    googletag.display = function (target) {
        if (!loadOnDisplay) return;
        var id = target && target.nodeType === 1 ? target.id : target;
        slots.forEach(function (slot) { if (slot === target || slot.getSlotElementId() === id) request(slot); });
    };
    googletag.destroySlots = function (only) {
        var remaining = Array.isArray(only) ? slots.filter(function (slot) { return only.indexOf(slot) === -1; }) : [];
        var changed = remaining.length !== slots.length;
        slots = remaining;
        return changed;
    };
    googletag.enums = {
        OutOfPageFormat: enumeration({ TOP_ANCHOR: 2, BOTTOM_ANCHOR: 3, REWARDED: 4, INTERSTITIAL: 5, AD_INTENTS: 6,
            GAME_MANUAL_INTERSTITIAL: 7, LEFT_SIDE_RAIL: 8, RIGHT_SIDE_RAIL: 9 }),
        TrafficSource: enumeration({ PURCHASED: 1, ORGANIC: 2 })
    };
    googletag.getVersion = function () { return ''; };
    googletag._loaded_ = true;
    googletag.apiReady = true;
    googletag.pubadsReady = true;
    googletag.cmd = { push: function () { for (var i = 0; i < arguments.length; i++) run(arguments[i]); return 0; } };
    window.googletag = googletag;
    if (queued && typeof queued.length === 'number') {
        for (var i = 0; i < queued.length; i++) run(queued[i]);
    }
})();
