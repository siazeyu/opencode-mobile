/*
 * Web Speech API compatibility layer for the mobile WebView.
 *
 * Injected into the OpenChamber document before its scripts run. The native
 * side (SpeechBridge.kt) exposes OpenCodeMobileSpeech and calls the callbacks
 * installed below. Every recognition and utterance gets an id so late native
 * events cannot disturb the recognition or utterance that replaced it.
 *
 * The shim is idempotent: the fallback injection on page-finished can run
 * again without replacing live recognitions.
 */
(function () {
  if (window.__ocMobileSpeechInstalled) return;
  var bridge = window.OpenCodeMobileSpeech;
  if (!bridge) return;
  window.__ocMobileSpeechInstalled = true;

  // The native bridge rejects calls without this per-page token. An external
  // iframe cannot read the token from the runtime document (cross-origin).
  function bridgeToken() {
    return window.__ocMobileSpeechToken || '';
  }

  function makeEvent(type, extra) {
    var event = { type: type, target: null };
    if (extra) {
      for (var key in extra) {
        if (Object.prototype.hasOwnProperty.call(extra, key)) event[key] = extra[key];
      }
    }
    return event;
  }

  function fire(target, name, event) {
    if (!target) return;
    var handler = target[name];
    if (typeof handler === 'function') {
      try {
        handler.call(target, event);
      } catch (error) {
        console.error('[MobileSpeech] handler ' + name + ' failed:', error);
      }
    }
    if (event && event.type && typeof target.dispatchEvent === 'function') {
      try {
        target.dispatchEvent(event);
      } catch (error) {
        console.warn('[MobileSpeech] dispatchEvent failed:', error);
      }
    }
  }

  var nextId = 1;
  function makeId(prefix) {
    nextId += 1;
    return prefix + '-' + nextId;
  }

  var currentRecognition = null;
  var currentUtterance = null;

  function SpeechRecognition() {
    this.lang = 'en-US';
    this.continuous = false;
    this.interimResults = false;
    this.maxAlternatives = 1;
    this.onstart = null;
    this.onaudiostart = null;
    this.onsoundstart = null;
    this.onresult = null;
    this.onerror = null;
    this.onend = null;
    this._started = false;
    this._id = '';
  }

  SpeechRecognition.prototype.start = function () {
    if (this._started) throw new Error('Speech recognition is already running');
    this._started = true;
    this._id = makeId('rec');
    currentRecognition = this;
    try {
      bridge.startRecognition(this._id, this.lang || 'en-US', bridgeToken());
    } catch (error) {
      this._started = false;
      currentRecognition = null;
      fire(this, 'onerror', makeEvent('error', { error: 'service-not-allowed' }));
      throw error;
    }
  };

  SpeechRecognition.prototype.stop = function () {
    if (currentRecognition === this && this._id) bridge.stopRecognition(this._id, bridgeToken());
  };

  SpeechRecognition.prototype.abort = function () {
    if (currentRecognition !== this) return;
    var id = this._id;
    bridge.abortRecognition(id, bridgeToken());
    currentRecognition = null;
    this._started = false;
    fire(this, 'onend', makeEvent('end'));
  };

  function SpeechSynthesisUtterance(text) {
    this.text = text === null || text === undefined ? '' : String(text);
    this.lang = '';
    this.voice = null;
    this.rate = 1;
    this.pitch = 1;
    this.volume = 1;
    this.onstart = null;
    this.onend = null;
    this.onerror = null;
    this._id = '';
  }

  function SpeechSynthesis() {
    this._voices = [];
    this._listeners = {};
    this.onvoiceschanged = null;
    this.speaking = false;
    this.pending = false;
    this.paused = false;
  }

  SpeechSynthesis.prototype.getVoices = function () {
    return this._voices.slice();
  };

  SpeechSynthesis.prototype.speak = function (utterance) {
    if (!utterance) return;
    if (!utterance.text) {
      window.setTimeout(function () {
        fire(utterance, 'onend', makeEvent('end'));
      }, 0);
      return;
    }
    var voice = utterance.voice || null;
    utterance._id = makeId('say');
    currentUtterance = utterance;
    this.speaking = true;
    var options = {
      id: utterance._id,
      text: utterance.text,
      lang: utterance.lang || navigator.language || 'en-US',
      rate: Number(utterance.rate) || 1,
      pitch: Number(utterance.pitch) || 1,
      volume: utterance.volume === undefined ? 1 : Number(utterance.volume),
      voiceName: voice ? (voice.name || voice.voiceURI || null) : null
    };
    try {
      bridge.speak(JSON.stringify(options), bridgeToken());
    } catch (error) {
      this.speaking = false;
      if (currentUtterance === utterance) currentUtterance = null;
      fire(utterance, 'onerror', makeEvent('error', { error: 'synthesis-failed' }));
      fire(utterance, 'onend', makeEvent('end'));
    }
  };

  SpeechSynthesis.prototype.cancel = function () {
    var utterance = currentUtterance;
    currentUtterance = null;
    this.speaking = false;
    bridge.cancelSpeech(utterance && utterance._id ? utterance._id : '', bridgeToken());
    // Report the end now; the native acknowledgement for this id is ignored
    // once a newer utterance has taken over.
    if (utterance) fire(utterance, 'onend', makeEvent('end'));
  };

  SpeechSynthesis.prototype.pause = function () {
    this.paused = true;
    bridge.pauseSpeech(bridgeToken());
  };

  SpeechSynthesis.prototype.resume = function () {
    this.paused = false;
    bridge.resumeSpeech(bridgeToken());
  };

  SpeechSynthesis.prototype.addEventListener = function (type, listener) {
    if (typeof listener !== 'function') return;
    (this._listeners[type] || (this._listeners[type] = [])).push(listener);
  };

  SpeechSynthesis.prototype.removeEventListener = function (type, listener) {
    var list = this._listeners[type] || [];
    var index = list.indexOf(listener);
    if (index >= 0) list.splice(index, 1);
  };

  SpeechSynthesis.prototype.dispatchEvent = function (event) {
    var list = (this._listeners[event.type] || []).slice();
    for (var i = 0; i < list.length; i += 1) {
      try {
        list[i].call(this, event);
      } catch (error) {
        console.error('[MobileSpeech] voices listener failed:', error);
      }
    }
    return true;
  };

  var synthesis = new SpeechSynthesis();

  var callbacks = {
    onRecognitionStart: function (id) {
      if (!currentRecognition || currentRecognition._id !== id) return;
      fire(currentRecognition, 'onstart', makeEvent('start'));
      fire(currentRecognition, 'onaudiostart', makeEvent('audiostart'));
    },

    onRecognitionSoundStart: function (id) {
      if (!currentRecognition || currentRecognition._id !== id) return;
      fire(currentRecognition, 'onsoundstart', makeEvent('soundstart'));
    },

    onRecognitionResult: function (id, json) {
      var recognition = currentRecognition;
      if (!recognition || recognition._id !== id) return;
      var data = null;
      try {
        data = typeof json === 'string' ? JSON.parse(json) : json;
      } catch (error) {
        return;
      }
      if (!data) return;

      var alternative = {
        transcript: data.transcript || '',
        confidence: typeof data.confidence === 'number' ? data.confidence : 1
      };
      var result = {
        0: alternative,
        length: 1,
        isFinal: !!data.isFinal
      };
      result.item = function (index) { return this[index]; };
      var resultList = {
        0: result,
        length: 1
      };
      resultList.item = function (index) { return this[index]; };
      fire(recognition, 'onresult', makeEvent('result', {
        resultIndex: 0,
        results: resultList
      }));
    },

    onRecognitionError: function (id, error) {
      if (!currentRecognition || currentRecognition._id !== id) return;
      fire(currentRecognition, 'onerror', makeEvent('error', { error: error }));
    },

    onRecognitionEnd: function (id) {
      var recognition = currentRecognition;
      if (!recognition || recognition._id !== id) return;
      currentRecognition = null;
      recognition._started = false;
      fire(recognition, 'onend', makeEvent('end'));
    },

    onSpeechStart: function (id) {
      if (!currentUtterance || currentUtterance._id !== id) return;
      fire(currentUtterance, 'onstart', makeEvent('start'));
    },

    onSpeechEnd: function (id) {
      var utterance = currentUtterance;
      if (!utterance || utterance._id !== id) return;
      synthesis.speaking = false;
      currentUtterance = null;
      fire(utterance, 'onend', makeEvent('end'));
    },

    onSpeechError: function (id, error) {
      if (!currentUtterance || currentUtterance._id !== id) return;
      fire(currentUtterance, 'onerror', makeEvent('error', { error: error }));
    },

    onVoicesChanged: function (json) {
      try {
        synthesis._voices = typeof json === 'string' ? JSON.parse(json) : json;
      } catch (error) {
        synthesis._voices = [];
      }
      fire(synthesis, 'onvoiceschanged', makeEvent('voiceschanged'));
    }
  };

  window.__ocMobileSpeechCallbacks = callbacks;

  function defineGlobal(name, value) {
    try {
      Object.defineProperty(window, name, {
        value: value,
        configurable: true,
        writable: true
      });
    } catch (error) {
      window[name] = value;
    }
  }

  defineGlobal('SpeechRecognition', SpeechRecognition);
  defineGlobal('webkitSpeechRecognition', SpeechRecognition);
  defineGlobal('SpeechSynthesisUtterance', SpeechSynthesisUtterance);
  defineGlobal('speechSynthesis', synthesis);

  callbacks.onVoicesChanged(bridge.getVoices(bridgeToken()));
})();
