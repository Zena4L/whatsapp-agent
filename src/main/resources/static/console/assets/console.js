// Seller console behaviour. Loaded as a file so the Content-Security-Policy can forbid inline scripts.
(function () {
  // Send the CSRF token with every htmx request.
  document.addEventListener('htmx:configRequest', function (e) {
    var token = document.querySelector('meta[name="_csrf"]');
    var header = document.querySelector('meta[name="_csrf_header"]');
    if (token && header) e.detail.headers[header.content] = token.content;
  });

  // Keep the newest message in view, unless the seller scrolled up to read (the inbox polls every 10 s).
  var stick = true;
  document.addEventListener('scroll', function (e) {
    if (e.target && e.target.id === 'chat-log') stick = e.target.scrollHeight - e.target.scrollTop - e.target.clientHeight < 60;
  }, true);
  function scrollChat() {
    var log = document.getElementById('chat-log');
    if (log && stick) log.scrollTop = log.scrollHeight;
  }

  // Test chat: show the customer's message at once, clear the box, keep the newest message in view.
  document.addEventListener('htmx:beforeRequest', function (e) {
    var form = e.target.closest && e.target.closest('[data-chat-send]');
    if (!form) return;
    var voice = form.hasAttribute('data-voice');
    var photo = form.hasAttribute('data-photo');
    var input = voice ? null : document.querySelector('[data-chat-send] input[name="text"]');
    var text = photo ? 'Photo' + (input && input.value.trim() ? ': ' + input.value.trim() : '')
      : input ? input.value.trim() : (form.dataset.label || '');
    if (!text) { e.preventDefault(); return; }
    var bubble = document.createElement('div');
    bubble.className = 'bubble customer pending';
    bubble.textContent = voice ? text + ' · listening…' : photo ? text + ' · looking…' : text;
    var log = document.getElementById('chat-log');
    var typing = document.getElementById('typing');
    log.insertBefore(bubble, typing);
    if (input) input.value = '';
    document.querySelectorAll('.quick button').forEach(function (b) { b.disabled = true; });
    stick = true;
    scrollChat();
  });
  document.addEventListener('htmx:afterRequest', function (e) {
    if (!(e.target.closest && e.target.closest('[data-chat-send]'))) return;
    document.querySelectorAll('.bubble.pending').forEach(function (b) { b.remove(); });
    attachRecording();
    var input = document.querySelector('[data-chat-send] input[name="text"]');
    if (input && (wide.matches || document.activeElement === input)) input.focus();
  });
  // Phase C.7: a test-chat photo carries the text box as its caption; the file input is cleared for the next one.
  document.addEventListener('htmx:configRequest', function (e) {
    var form = e.target.closest && e.target.closest('form[data-photo]');
    if (!form) return;
    var input = document.querySelector('[data-chat-send] input[name="text"]');
    e.detail.parameters.caption = input ? input.value.trim() : '';
  });
  document.addEventListener('htmx:afterRequest', function (e) {
    var form = e.target.closest && e.target.closest('form[data-photo]');
    if (form) form.reset();
  });
  document.addEventListener('htmx:afterSettle', scrollChat);
  document.addEventListener('DOMContentLoaded', scrollChat);

  // P4.1 test chat: record a voice note in the browser and send it as a customer would.
  // Tap the mic to start, tap again to send (or ✕ to drop it). Stops by itself after a minute.
  var rec = null;
  var starting = false;  // a second tap while the microphone prompt is open must not start a second recorder
  var lastRecordingUrl = null;

  function recordingSupported() {
    return !!(window.MediaRecorder && navigator.mediaDevices && navigator.mediaDevices.getUserMedia && window.DataTransfer);
  }
  function pickType() {
    var types = ['audio/ogg;codecs=opus', 'audio/webm;codecs=opus', 'audio/webm', 'audio/mp4'];
    for (var i = 0; i < types.length; i++) if (MediaRecorder.isTypeSupported(types[i])) return types[i];
    return '';
  }
  function clock(seconds) { return Math.floor(seconds / 60) + ':' + ('0' + (seconds % 60)).slice(-2); }
  function systemBubble(text) {
    var log = document.getElementById('chat-log');
    var typing = document.getElementById('typing');
    if (!log || !typing) return;
    var b = document.createElement('div');
    b.className = 'bubble system';
    b.textContent = text;
    log.insertBefore(b, typing);
    stick = true;
    scrollChat();
  }
  function announce(form, text) {
    var live = form.querySelector('[data-rec-announce]');
    if (live) live.textContent = text;
  }
  function setRecording(form, on) {
    form.classList.toggle('recording', on);
    announce(form, on ? 'Recording. Tap the microphone again to send.' : '');
    var btn = form.querySelector('[data-rec]');
    btn.setAttribute('aria-label', on ? 'Stop and send the voice note' : 'Record a voice note');
    btn.title = btn.getAttribute('aria-label');
  }
  function startRecording(form) {
    if (!recordingSupported()) { systemBubble('This browser can\'t record audio here.'); return; }
    if (starting) return;
    starting = true;
    var maxSeconds = parseInt(form.querySelector('[data-rec]').getAttribute('data-max-seconds'), 10) || 60;
    navigator.mediaDevices.getUserMedia({ audio: true }).then(function (stream) {
      starting = false;
      var type = pickType();
      // About WhatsApp's own voice-note quality (Opus around 32 kbit/s), so a minute stays well under the limit.
      var options = { audioBitsPerSecond: 32000 };
      if (type) options.mimeType = type;
      var mr = new MediaRecorder(stream, options);
      rec = { mr: mr, stream: stream, form: form, chunks: [], send: true, seconds: 0 };
      var r = rec;
      mr.ondataavailable = function (ev) { if (ev.data && ev.data.size) r.chunks.push(ev.data); };
      mr.onstop = function () { finishRecording(r); };
      mr.start();
      setRecording(form, true);
      var time = form.querySelector('[data-rec-time]');
      time.textContent = '0:00';
      r.timer = setInterval(function () {
        r.seconds++;
        time.textContent = clock(r.seconds);
        if (r.seconds >= maxSeconds) stopRecording(true);
      }, 1000);
    }).catch(function () {
      starting = false;
      systemBubble('Microphone access was blocked. Allow the microphone for this site to record a voice note.');
    });
  }
  function stopRecording(send) {
    if (!rec) return;
    rec.send = send;
    clearInterval(rec.timer);
    if (rec.mr.state !== 'inactive') rec.mr.stop();
    else finishRecording(rec);
  }
  function finishRecording(r) {
    r.stream.getTracks().forEach(function (t) { t.stop(); });
    setRecording(r.form, false);
    rec = null;
    if (!r.send || !r.chunks.length) return;
    if (r.seconds < 1) { systemBubble('That was too short to send. Hold on a little longer.'); return; }
    var type = r.mr.mimeType || 'audio/webm';
    var ext = type.indexOf('ogg') >= 0 ? 'ogg' : type.indexOf('mp4') >= 0 ? 'm4a' : 'webm';
    var blob = new Blob(r.chunks, { type: type });
    if (lastRecordingUrl) URL.revokeObjectURL(lastRecordingUrl);
    lastRecordingUrl = URL.createObjectURL(blob);
    var voiceForm = document.querySelector('form[data-voice]');
    var dt = new DataTransfer();
    dt.items.add(new File([blob], 'voice-note.' + ext, { type: type }));
    voiceForm.querySelector('input[type="file"]').files = dt.files;
    voiceForm.dataset.label = 'Voice note ' + clock(r.seconds);
    htmx.trigger(voiceForm, 'submit');
  }
  // The reply comes back with the bubble marked data-voice-new: add a player so the seller can hear what was sent.
  function attachRecording() {
    var bubble = document.querySelector('[data-voice-new]');
    if (!bubble) return;
    bubble.removeAttribute('data-voice-new');
    if (!lastRecordingUrl) return;
    var audio = document.createElement('audio');
    audio.controls = true;
    audio.preload = 'metadata';
    audio.src = lastRecordingUrl;
    lastRecordingUrl = null;  // the player owns it now
    bubble.insertBefore(audio, bubble.children[1] || null);
  }
  document.addEventListener('click', function (e) {
    var btn = e.target.closest && e.target.closest('[data-rec]');
    if (btn) { e.preventDefault(); if (rec) stopRecording(true); else startRecording(btn.closest('form')); return; }
    if (e.target.closest && e.target.closest('[data-rec-cancel]')) { e.preventDefault(); stopRecording(false); }
  });
  document.addEventListener('DOMContentLoaded', function () {
    if (!recordingSupported()) document.querySelectorAll('[data-rec]').forEach(function (b) { b.hidden = true; });
  });

  // A request that failed (network down, server error, recording too big) must say so, not vanish.
  function requestFailed(e) {
    var form = e.target.closest && e.target.closest('[data-chat-send]');
    if (!form) return;
    document.querySelectorAll('.bubble.pending').forEach(function (b) { b.remove(); });
    var input = form.querySelector('input[name="text"]');
    var said = e.detail && e.detail.requestConfig && e.detail.requestConfig.parameters && e.detail.requestConfig.parameters.text;
    if (input && said && !input.value) input.value = said;  // give the seller their words back
    document.querySelectorAll('.quick button').forEach(function (b) { b.disabled = false; });
    systemBubble('That didn\'t go through. Check your connection and try again.');
  }
  document.addEventListener('htmx:responseError', requestFailed);
  document.addEventListener('htmx:sendError', requestFailed);

  // Ask before destructive buttons marked data-confirm, and send a plain form once: a double tap must not send a
  // customer the same message twice or record a payment twice.
  document.addEventListener('submit', function (e) {
    var form = e.target;
    var msg = form.getAttribute && form.getAttribute('data-confirm');
    if (msg && !window.confirm(msg)) { e.preventDefault(); return; }
    if (form.hasAttribute('hx-post') || (form.method || '').toLowerCase() !== 'post') return;
    if (form.dataset.sending) { e.preventDefault(); return; }
    form.dataset.sending = '1';
    // After the browser has read the form, so a clicked button's name and value still go with it.
    setTimeout(function () {
      form.querySelectorAll('button[type="submit"], button:not([type])').forEach(function (b) { b.disabled = true; });
    }, 0);
  });
  // Test chat: put the cursor in the message box on wide screens only. On a phone that would scroll past the
  // page heading and open the keyboard before the seller asked for it.
  var wide = window.matchMedia('(min-width: 861px)');
  document.addEventListener('DOMContentLoaded', function () {
    var box = document.querySelector('[data-autofocus]');
    if (box && wide.matches) box.focus({ preventScroll: true });
  });
  // The phone "More" sheet closes with Escape, and is closed again when coming Back to a page.
  document.addEventListener('keydown', function (e) {
    if (e.key !== 'Escape') return;
    document.querySelectorAll('details.more[open]').forEach(function (d) { d.open = false; d.querySelector('summary').focus(); });
  });
  window.addEventListener('pageshow', function () {
    document.querySelectorAll('details.more[open]').forEach(function (d) { d.open = false; });
  });
  // Coming back with the browser's Back button shows the page from cache: make its forms usable again.
  window.addEventListener('pageshow', function () {
    document.querySelectorAll('form[data-sending]').forEach(function (f) {
      delete f.dataset.sending;
      f.querySelectorAll('button').forEach(function (b) { b.disabled = false; });
    });
  });
})();
