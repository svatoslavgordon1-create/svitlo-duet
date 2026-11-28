// navigator.bluetooth for the native apps: forwards Web Bluetooth calls to
// CoreBluetooth on iOS (BLE.swift) or to Android BluetoothGatt (BleBridge.kt).
// Implements only what Svitlo Duet's page uses.
(function () {
  var ios = window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.ble;
  var android = window.AndroidBle;
  if (!ios && !android) return;
  if (window.__svitloNative) return; // already installed (document-start script + bundled copy)
  window.__svitloNative = true;
  // Android keeps animating in the background (foreground service), so no hand-off there
  if (android) window.__svitloAlwaysOn = true;
  var pending = {}, seq = 0, devices = {};

  function send(msg) {
    if (ios) ios.postMessage(msg);
    else android.post(JSON.stringify(msg));
  }

  function call(cmd, args) {
    return new Promise(function (resolve, reject) {
      var id = ++seq;
      pending[id] = { resolve: resolve, reject: reject };
      send({ id: id, cmd: cmd, args: args || {} });
    });
  }

  window.__bleReply = function (id, ok, value) {
    var p = pending[id];
    if (!p) return;
    delete pending[id];
    if (ok) { p.resolve(value); return; }
    var text = String(value || 'Bluetooth error');
    var m = /^(\w+Error): (.*)$/.exec(text);
    var err = new Error(m ? m[2] : text);
    err.name = m ? m[1] : 'NetworkError';
    p.reject(err);
  };

  window.__bleEvent = function (type, id) {
    var d = devices[id];
    if (d && type === 'disconnected') d._fire('gattserverdisconnected');
  };

  function bytesOf(v) {
    if (v instanceof Uint8Array) return Array.prototype.slice.call(v);
    if (v instanceof ArrayBuffer) return Array.prototype.slice.call(new Uint8Array(v));
    if (v && v.buffer) return Array.prototype.slice.call(new Uint8Array(v.buffer, v.byteOffset || 0, v.byteLength));
    return Array.prototype.slice.call(v || []);
  }

  function Characteristic(dev, svc, uuid) {
    this.uuid = uuid;
    this.properties = { writeWithoutResponse: true, write: false, read: true };
    // fire-and-forget: the native side keeps only the newest frame per stick and sends it
    // on its own writer thread, so the page never waits for a round trip (smoother on slow phones)
    this.writeValueWithoutResponse = function (v) {
      if (android) {
        send({ id: 0, cmd: 'write', args: { dev: dev, svc: svc, char: uuid, data: bytesOf(v) } });
        return Promise.resolve();
      }
      return call('write', { dev: dev, svc: svc, char: uuid, data: bytesOf(v) });
    };
    this.writeValue = this.writeValueWithoutResponse;
  }

  function Service(dev, uuid) {
    this.uuid = uuid;
    this.getCharacteristic = function (c) {
      return call('char', { dev: dev, svc: uuid, char: c }).then(function () { return new Characteristic(dev, uuid, c); });
    };
  }

  function Device(id, name) {
    var self = this, listeners = {};
    this.id = id;
    this.name = name;
    this.addEventListener = function (t, f) { (listeners[t] = listeners[t] || []).push(f); };
    this.removeEventListener = function (t, f) { listeners[t] = (listeners[t] || []).filter(function (x) { return x !== f; }); };
    this._fire = function (t) {
      if (t === 'gattserverdisconnected') self.gatt.connected = false;
      (listeners[t] || []).forEach(function (f) { try { f({ type: t, target: self }); } catch (e) {} });
    };
    this.gatt = {
      device: self,
      connected: false,
      connect: function () { var g = this; return call('connect', { dev: id }).then(function () { g.connected = true; return g; }); },
      disconnect: function () { this.connected = false; call('disconnect', { dev: id }).catch(function () {}); },
      getPrimaryService: function (u) { return call('service', { dev: id, svc: u }).then(function () { return new Service(id, u); }); }
    };
  }

  navigator.bluetooth = {
    requestDevice: function () {
      return call('request', {}).then(function (r) {
        var d = devices[r.id] || (devices[r.id] = new Device(r.id, r.name));
        return d;
      });
    },
    getDevices: function () { return Promise.resolve(Object.keys(devices).map(function (k) { return devices[k]; })); },
    getAvailability: function () { return Promise.resolve(true); }
  };
})();
