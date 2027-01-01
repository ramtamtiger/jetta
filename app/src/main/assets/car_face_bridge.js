(function () {
  if (window.__jettaHooked) return;
  window.__jettaHooked = true;

  // 1.23.1: visible press feedback + soft WebAudio tick for every shell button.
  if (!document.getElementById('jetta-press-style')) {
    var st = document.createElement('style');
    st.id = 'jetta-press-style';
    st.textContent =
      'button,.tile,.dbtn,.mc,.tb-ic,.src,.tile-lg,.navbtn{transition:transform .07s ease,filter .07s ease,box-shadow .1s ease!important;}' +
      '.jetta-pressed{transform:scale(.93)!important;filter:brightness(1.55)!important;' +
      'box-shadow:0 0 0 2px rgba(45,212,255,.65),0 0 18px rgba(45,212,255,.55)!important;}' +
      '.jetta-tap{outline:2px solid rgba(45,212,255,.9)!important;outline-offset:-2px!important;}';
    (document.head || document.documentElement).appendChild(st);
  }

  var audioCtx = null;
  function tick(freq) {
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      if (!audioCtx) audioCtx = new AC();
      if (audioCtx.state === 'suspended') audioCtx.resume();
      var t = audioCtx.currentTime;
      var osc = audioCtx.createOscillator();
      var gain = audioCtx.createGain();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(freq || 880, t);
      osc.frequency.exponentialRampToValueAtTime((freq || 880) * 0.55, t + 0.055);
      gain.gain.setValueAtTime(0.0001, t);
      gain.gain.exponentialRampToValueAtTime(0.045, t + 0.006);
      gain.gain.exponentialRampToValueAtTime(0.0001, t + 0.07);
      osc.connect(gain); gain.connect(audioCtx.destination);
      osc.start(t); osc.stop(t + 0.08);
    } catch (err) { /* audio is optional */ }
  }

  function pressTarget(e) {
    return e.target && e.target.closest
      ? e.target.closest('button,[data-action],.tile,.src,.mc,.dbtn,.tile-lg,.navbtn') : null;
  }
  document.addEventListener('pointerdown', function (e) {
    var el = pressTarget(e);
    if (!el) return;
    el.classList.add('jetta-pressed');
    el.classList.add('jetta-tap');
    tick(920);
    setTimeout(function () { el.classList.remove('jetta-tap'); }, 140);
    if (navigator.vibrate) { try { navigator.vibrate(8); } catch (err) {} }
  }, true);
  function release(e) {
    var el = pressTarget(e);
    if (el) el.classList.remove('jetta-pressed');
    // pointerup may target a child whose closest differs; clear all pressed buttons too.
    document.querySelectorAll('.jetta-pressed').forEach(function (n) { n.classList.remove('jetta-pressed'); });
  }
  document.addEventListener('pointerup', release, true);
  document.addEventListener('pointercancel', release, true);
  document.addEventListener('pointerleave', release, true);

  function host() { return window.JettaHost; }
  document.addEventListener('click', function (e) {
    var el = e.target && e.target.closest ? e.target.closest('[data-action]') : null;
    if (!el || !host()) return;
    var action = el.getAttribute('data-action');
    if (action === 'prev' || action === 'next' || action === 'play') {
      e.preventDefault(); e.stopImmediatePropagation();
      host().mediaKey(action);
      return;
    }
    if (action === 'open-apps') {
      e.preventDefault(); e.stopImmediatePropagation();
      host().showAppDrawer();
      return;
    }
    if (action === 'open-settings') {
      e.preventDefault(); e.stopImmediatePropagation();
      host().openSettings();
      return;
    }
    if (action === 'app') {
      var launch = el.getAttribute('data-launch');
      e.preventDefault(); e.stopImmediatePropagation();
      if (launch) host().launchShortcut(launch); else host().showAppDrawer();
    }
  }, true);
})();
