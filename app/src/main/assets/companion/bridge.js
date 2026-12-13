// The droiddeck object a companion page talks to. Pages load it with <script src="/droiddeck/bridge.js"></script>.
(function () {
  "use strict";
  const host = window.DroidDeckHost;
  const messageListeners = [];
  const statusListeners = [];
  const info = host ? JSON.parse(host.info()) : { appId: null, id: null, version: null, gameFiles: false, commands: false };
  const api = {
    version: 1,
    info: info,
    status: "waiting",
    onMessage(fn) { messageListeners.push(fn); },
    onStatus(fn) { statusListeners.push(fn); fn(api.status); },
    send(text) { return host ? host.send(String(text)) : false; },
    haptic(ms) { if (host) host.haptic(Math.max(1, Math.min(200, ms | 0 || 20))); },
    gameFileUrl(path) { return "/game/" + String(path).split("/").map(encodeURIComponent).join("/"); },
    async readGameFile(path) {
      const response = await fetch(api.gameFileUrl(path));
      if (!response.ok) throw new Error(path + ": " + response.status);
      return response.arrayBuffer();
    },
    _receive(batch) {
      for (const message of batch) for (const fn of messageListeners) {
        try { fn(message); } catch (error) { console.error(error); }
      }
    },
    _status(status) {
      api.status = status;
      for (const fn of statusListeners) {
        try { fn(status); } catch (error) { console.error(error); }
      }
    },
  };
  window.droiddeck = api;
})();
