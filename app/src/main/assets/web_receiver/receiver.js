(function () {
  "use strict";

  var TOKEN_KEY = "castly_tv_token";
  var NAME_KEY = "castly_tv_name";

  var pairView = document.getElementById("pair-view");
  var standbyView = document.getElementById("standby-view");
  var playerView = document.getElementById("player-view");

  var pairForm = document.getElementById("pair-form");
  var pinInput = document.getElementById("pin-input");
  var pairSubmit = document.getElementById("pair-submit");
  var pairError = document.getElementById("pair-error");

  var deviceNameEl = document.getElementById("device-name");
  var activateBtn = document.getElementById("activate-btn");
  var activateNote = document.getElementById("activate-note");
  var disconnectBtn = document.getElementById("disconnect-btn");

  var video = document.getElementById("video");
  var spinner = document.getElementById("spinner");
  var spinnerText = document.getElementById("spinner-text");
  var unmuteBanner = document.getElementById("unmute-banner");
  var playerError = document.getElementById("player-error");
  var playerErrorMsg = document.getElementById("player-error-msg");

  var osd = document.getElementById("osd");
  var osdLive = document.getElementById("osd-live");
  var osdTitle = document.getElementById("osd-title");
  var osdMuteBtn = document.getElementById("osd-mute-btn");
  var osdFsBtn = document.getElementById("osd-fs-btn");
  var osdProgressTrack = document.getElementById("osd-progress-track");
  var osdProgressFill = document.getElementById("osd-progress-fill");
  var osdStatusLabel = document.getElementById("osd-status-label");
  var osdTime = document.getElementById("osd-time");

  var authToken = null;
  var deviceName = "Navegador web";
  var mseSupported = !!(window.mpegts && typeof window.mpegts.isSupported === "function" && window.mpegts.isSupported());
  var nativeHlsSupported = false;
  try {
    var canHls = video.canPlayType("application/vnd.apple.mpegurl") || video.canPlayType("application/x-mpegURL");
    nativeHlsSupported = !!(canHls && canHls !== "");
  } catch (e) {
    nativeHlsSupported = false;
  }
  var userInteracted = false;
  var desiredMuted = false;
  var usingNativeHls = false;
  var desiredRate = 1.0;
  var displayState = {
    aspectFit: "contain",
    subSize: "medium",
    subColor: "white",
    subBg: "dark"
  };
  var cueStyleEl = null;

  var currentLoad = null;
  var player = null;
  var trackEl = null;
  var endedHandled = false;
  var mirrorRetries = 0;
  var mirrorRetryAt = 0;
  var mirrorRetryTimer = null;
  var fatalError = null;
  var isBuffering = false;

  var polling = false;
  var pollXhr = null;
  var lastSeq = 0;
  var pollBackoffMs = 500;
  var stateTimer = null;
  var osdTimer = null;

  function showView(view) {
    pairView.classList.add("hidden");
    standbyView.classList.add("hidden");
    playerView.classList.add("hidden");
    view.classList.remove("hidden");
  }

  function setPairError(msg) {
    if (msg) {
      pairError.textContent = msg;
      pairError.classList.remove("hidden");
    } else {
      pairError.textContent = "";
      pairError.classList.add("hidden");
    }
  }

  function showOsd(keepVisible) {
    osd.classList.remove("osd-hidden");
    if (osdTimer) {
      clearTimeout(osdTimer);
      osdTimer = null;
    }
    if (!keepVisible && !video.paused && !video.ended) {
      osdTimer = setTimeout(function () {
        osd.classList.add("osd-hidden");
      }, 4000);
    }
  }

  function formatClock(ms) {
    if (!ms || ms < 0) ms = 0;
    var totalSec = Math.floor(ms / 1000);
    var hours = Math.floor(totalSec / 3600);
    var mins = Math.floor((totalSec % 3600) / 60);
    var secs = totalSec % 60;
    var mStr = (mins < 10 ? "0" : "") + mins;
    var sStr = (secs < 10 ? "0" : "") + secs;
    if (hours > 0) return hours + ":" + mStr + ":" + sStr;
    return mStr + ":" + sStr;
  }

  function updateButtonsText() {
    osdMuteBtn.textContent = video.muted ? "Activar sonido" : "Silencio";
    var inFs = !!(document.fullscreenElement || document.webkitFullscreenElement);
    osdFsBtn.textContent = inFs ? "Salir pantalla completa" : "Pantalla completa";
  }

  function toggleFullscreen() {
    var docEl = document.documentElement;
    var inFs = !!(document.fullscreenElement || document.webkitFullscreenElement);
    if (!inFs) {
      if (docEl.requestFullscreen) {
        docEl.requestFullscreen().catch(function () {});
      } else if (docEl.webkitRequestFullscreen) {
        docEl.webkitRequestFullscreen();
      }
    } else {
      if (document.exitFullscreen) {
        document.exitFullscreen().catch(function () {});
      } else if (document.webkitExitFullscreen) {
        document.webkitExitFullscreen();
      }
    }
    updateButtonsText();
  }

  function markInteracted(allowFullscreen) {
    userInteracted = true;
    desiredMuted = false;
    try {
      video.muted = false;
    } catch (e) {}
    unmuteBanner.classList.add("hidden");
    if (activateNote) activateNote.classList.remove("hidden");
    if (allowFullscreen) toggleFullscreen();
    updateButtonsText();
  }

  function httpJson(method, url, bodyObj, token, timeoutMs, callback) {
    var xhr = new XMLHttpRequest();
    // Un corte dispara onreadystatechange y además onerror: se avisa una sola vez
    var done = false;
    function finish(status, data) {
      if (done) return;
      done = true;
      callback(status, data);
    }
    xhr.open(method, url, true);
    if (timeoutMs > 0) xhr.timeout = timeoutMs;
    if (token) xhr.setRequestHeader("X-Castly-Token", token);
    if (bodyObj !== null && bodyObj !== undefined) {
      xhr.setRequestHeader("Content-Type", "application/json; charset=utf-8");
    }
    xhr.onreadystatechange = function () {
      if (xhr.readyState !== 4) return;
      var parsed = null;
      if (xhr.responseText) {
        try {
          parsed = JSON.parse(xhr.responseText);
        } catch (e) {
          parsed = null;
        }
      }
      finish(xhr.status, parsed);
    };
    xhr.ontimeout = function () {
      finish(0, null);
    };
    xhr.onerror = function () {
      finish(0, null);
    };
    xhr.send(bodyObj !== null && bodyObj !== undefined ? JSON.stringify(bodyObj) : null);
    return xhr;
  }

  function saveSession(token, name) {
    authToken = token;
    deviceName = name || "Navegador web";
    try {
      sessionStorage.setItem(TOKEN_KEY, token);
      sessionStorage.setItem(NAME_KEY, deviceName);
    } catch (e) {}
    deviceNameEl.textContent = deviceName;
  }

  function clearSession() {
    authToken = null;
    try {
      sessionStorage.removeItem(TOKEN_KEY);
      sessionStorage.removeItem(NAME_KEY);
    } catch (e) {}
  }

  function computeDurationMs() {
    if (!currentLoad) return 0;
    if (currentLoad.mode === "mpegts_live") return 0;
    var elDur = video.duration;
    if (typeof elDur === "number" && isFinite(elDur) && elDur > 0) {
      return Math.round(elDur * 1000);
    }
    return currentLoad.durationMs || 0;
  }

  function computePositionMs(durationMs) {
    if (!currentLoad) return 0;
    if (endedHandled && currentLoad.mode !== "mpegts_live" && durationMs > 0) {
      var relEnd = durationMs - (currentLoad.startOffsetMs || 0);
      return relEnd > 0 ? relEnd : durationMs;
    }
    var cur = typeof video.currentTime === "number" && isFinite(video.currentTime) ? video.currentTime : 0;
    return Math.max(0, Math.round(cur * 1000));
  }

  function currentDlnaState() {
    if (!currentLoad || fatalError) return "STOPPED";
    if (endedHandled && currentLoad.mode !== "mpegts_live") return "STOPPED";
    if (video.error) return "STOPPED";
    if (isBuffering && video.paused) return "TRANSITIONING";
    if (isBuffering && video.readyState < 3) return "TRANSITIONING";
    if (video.paused) return "PAUSED_PLAYBACK";
    return "PLAYING";
  }

  function updateOsdMetrics() {
    if (!currentLoad) return;
    var durationMs = computeDurationMs();
    var localPosMs = computePositionMs(durationMs);
    var absPosMs = (currentLoad.startOffsetMs || 0) + localPosMs;
    var state = currentDlnaState();

    if (fatalError) {
      osdStatusLabel.textContent = "Error de reproducción";
    } else if (state === "TRANSITIONING") {
      osdStatusLabel.textContent = "Cargando…";
    } else if (state === "PAUSED_PLAYBACK") {
      osdStatusLabel.textContent = "En pausa";
    } else if (endedHandled) {
      osdStatusLabel.textContent = "Finalizado";
    } else {
      osdStatusLabel.textContent = "Reproduciendo";
    }

    if (currentLoad.mode === "mpegts_live") {
      osdLive.classList.remove("hidden");
      osdProgressTrack.classList.add("hidden");
      osdTime.textContent = "EN VIVO";
    } else {
      osdLive.classList.add("hidden");
      osdProgressTrack.classList.remove("hidden");
      if (durationMs > 0) {
        var clamped = Math.min(absPosMs, durationMs);
        var pct = Math.min(100, Math.max(0, (clamped / durationMs) * 100));
        osdProgressFill.style.width = pct.toFixed(2) + "%";
        osdTime.textContent = formatClock(clamped) + " / " + formatClock(durationMs);
      } else {
        osdProgressFill.style.width = "0%";
        osdTime.textContent = formatClock(absPosMs);
      }
    }
    updateButtonsText();
  }

  function reportState(forceError) {
    if (!authToken) return;
    var durationMs = computeDurationMs();
    var posMs = computePositionMs(durationMs);
    var state = currentDlnaState();
    var errMsg = forceError || fatalError;
    var status = errMsg ? "ERROR_OCCURRED" : "OK";
    var vol = typeof video.volume === "number" && isFinite(video.volume) ? Math.round(video.volume * 100) : 100;

    var payload = {
      state: state,
      status: status,
      positionMs: posMs,
      durationMs: durationMs,
      volume: vol,
      muted: !!video.muted,
      trackUri: currentLoad ? currentLoad.trackUri : null,
      error: errMsg || null,
      mse: mseSupported,
      nativeHls: nativeHlsSupported
    };
    updateOsdMetrics();
    httpJson("POST", "/tv/state", payload, authToken, 4000, function (code) {
      if (code === 401 || code === 403) {
        handleRemoteDisconnect("La sesión venció en Castly.");
      }
    });
  }

  function startStateTimer() {
    stopStateTimer();
    var idleTicks = 0;
    stateTimer = setInterval(function () {
      if (currentLoad) {
        idleTicks = 0;
        reportState();
      } else if (authToken) {
        idleTicks++;
        if (idleTicks >= 8) {
          idleTicks = 0;
          reportState();
        }
      }
    }, 1000);
  }

  function stopStateTimer() {
    if (stateTimer) {
      clearInterval(stateTimer);
      stateTimer = null;
    }
  }

  function applyDisplayPrefs(fit, subSize, subColor, subBg) {
    if (fit === "cover" || fit === "fill" || fit === "contain") {
      displayState.aspectFit = fit;
    }
    if (subSize === "small" || subSize === "medium" || subSize === "large") {
      displayState.subSize = subSize;
    }
    if (subColor === "white" || subColor === "yellow") {
      displayState.subColor = subColor;
    }
    if (subBg === "dark" || subBg === "soft" || subBg === "none") {
      displayState.subBg = subBg;
    }

    try {
      video.style.objectFit = displayState.aspectFit;
    } catch (e) {}

    var fontSize = displayState.subSize === "small"
      ? "clamp(15px, 2.2vw, 28px)"
      : (displayState.subSize === "large" ? "clamp(26px, 4.4vw, 58px)" : "clamp(20px, 3.2vw, 44px)");
    var fg = displayState.subColor === "yellow" ? "#fde047" : "#ffffff";
    var bg = displayState.subBg === "none"
      ? "transparent"
      : (displayState.subBg === "soft" ? "rgba(0, 0, 0, 0.40)" : "rgba(0, 0, 0, 0.78)");
    var shadow = displayState.subBg === "none"
      ? "0 2px 6px rgba(0, 0, 0, 0.96), 0 0 2px rgba(0, 0, 0, 0.96)"
      : "0 2px 4px rgba(0, 0, 0, 0.9)";

    if (!cueStyleEl) {
      cueStyleEl = document.getElementById("castly-cue-style");
      if (!cueStyleEl) {
        cueStyleEl = document.createElement("style");
        cueStyleEl.id = "castly-cue-style";
        (document.head || document.documentElement).appendChild(cueStyleEl);
      }
    }
    cueStyleEl.textContent = "video::cue { font-size: " + fontSize + "; color: " + fg + "; background-color: " + bg + "; text-shadow: " + shadow + "; }";
  }

  function applyPlaybackRate(rate) {
    if (typeof rate !== "number" || !isFinite(rate)) return;
    var clamped = Math.max(0.5, Math.min(2.5, rate));
    desiredRate = clamped;
    var effective = (currentLoad && (currentLoad.isScreenMirror || currentLoad.mode === "mpegts_live")) ? 1.0 : clamped;
    try {
      video.defaultPlaybackRate = effective;
      video.playbackRate = effective;
    } catch (e) {}
  }

  function destroyPlayer() {
    if (mirrorRetryTimer) {
      clearTimeout(mirrorRetryTimer);
      mirrorRetryTimer = null;
    }
    usingNativeHls = false;
    isBuffering = false;
    fatalError = null;
    endedHandled = false;
    spinner.classList.add("hidden");
    playerError.classList.add("hidden");
    unmuteBanner.classList.add("hidden");

    if (trackEl) {
      try {
        if (trackEl.parentNode) trackEl.parentNode.removeChild(trackEl);
      } catch (e) {}
      trackEl = null;
    }
    var oldTracks = video.querySelectorAll("track");
    for (var i = 0; i < oldTracks.length; i++) {
      try {
        oldTracks[i].parentNode.removeChild(oldTracks[i]);
      } catch (e) {}
    }

    if (player) {
      try {
        player.pause();
      } catch (e) {}
      try {
        player.unload();
      } catch (e) {}
      try {
        player.detachMediaElement();
      } catch (e) {}
      try {
        player.destroy();
      } catch (e) {}
      player = null;
    }

    try {
      video.pause();
    } catch (e) {}
    try {
      video.removeAttribute("src");
      video.load();
    } catch (e) {}
  }

  function showFatalError(msg) {
    fatalError = msg;
    isBuffering = false;
    spinner.classList.add("hidden");
    playerErrorMsg.textContent = msg;
    playerError.classList.remove("hidden");
    showOsd(true);
    reportState(msg);
  }

  function attachSubtitles(subUrl) {
    if (!subUrl) return;
    trackEl = document.createElement("track");
    trackEl.kind = "subtitles";
    trackEl.label = "Español";
    trackEl.srclang = "es";
    trackEl.default = true;
    trackEl.src = subUrl;
    video.appendChild(trackEl);
    setTimeout(function () {
      try {
        if (video.textTracks && video.textTracks.length > 0) {
          video.textTracks[0].mode = "showing";
        }
      } catch (e) {}
    }, 50);
  }

  function tryStartPlayback() {
    try {
      video.muted = !!desiredMuted;
    } catch (e) {}
    var playPromise = null;
    try {
      playPromise = video.play();
    } catch (e) {
      playPromise = null;
    }
    if (playPromise && typeof playPromise.then === "function") {
      playPromise.then(function () {
        if (!desiredMuted && video.muted) {
          unmuteBanner.classList.remove("hidden");
          unmuteBanner.focus();
        }
        updateButtonsText();
      }).catch(function () {
        try {
          video.muted = true;
          var mutedPromise = video.play();
          if (mutedPromise && typeof mutedPromise.then === "function") {
            mutedPromise.then(function () {
              unmuteBanner.classList.remove("hidden");
              unmuteBanner.focus();
              updateButtonsText();
            }).catch(function () {
              showOsd(true);
            });
          } else {
            unmuteBanner.classList.remove("hidden");
          }
        } catch (err) {}
      });
    } else if (!desiredMuted && video.muted) {
      unmuteBanner.classList.remove("hidden");
    }
  }

  function startMpegTsPlayback(cmd) {
    if (!mseSupported) {
      showFatalError("Este navegador no soporta MSE para reproducir streams HLS o espejo de pantalla. Probá con MP4 o usá Chrome/Edge/TV moderno.");
      return;
    }
    var isLiveMode = cmd.mode === "mpegts_live";
    var mediaDataSource = {
      type: "mpegts",
      isLive: true,
      url: cmd.url
    };
    var config = isLiveMode ? {
      enableWorker: false,
      enableStashBuffer: false,
      liveBufferLatencyChasing: true,
      liveBufferLatencyMaxLatency: 2.5,
      liveBufferLatencyMinRemain: 0.5,
      autoCleanupSourceBuffer: true,
      autoCleanupMaxBackwardDuration: 25,
      autoCleanupMinBackwardDuration: 12
    } : {
      enableWorker: false,
      enableStashBuffer: true,
      stashInitialSize: 384 * 1024,
      liveBufferLatencyChasing: false,
      autoCleanupSourceBuffer: true,
      autoCleanupMaxBackwardDuration: 60,
      autoCleanupMinBackwardDuration: 30
    };

    var created = window.mpegts.createPlayer(mediaDataSource, config);
    player = created;

    created.on(window.mpegts.Events.ERROR, function (errType, errDetail, errInfo) {
      if (player !== created || !currentLoad) return;
      // El tope es para fallas seguidas: un error aislado mucho después arranca la cuenta de nuevo
      if (Date.now() - mirrorRetryAt > 30000) mirrorRetries = 0;
      if (currentLoad.isScreenMirror && errType === window.mpegts.ErrorTypes.MEDIA_ERROR && mirrorRetries < 3) {
        mirrorRetries++;
        mirrorRetryAt = Date.now();
        isBuffering = true;
        spinner.classList.remove("hidden");
        spinnerText.textContent = "Ajustando pantalla…";
        mirrorRetryTimer = setTimeout(function () {
          if (player !== created || !currentLoad) return;
          var reloadCmd = currentLoad;
          destroyPlayer();
          currentLoad = reloadCmd;
          isBuffering = true;
          spinner.classList.remove("hidden");
          startMpegTsPlayback(reloadCmd);
        }, 400);
        return;
      }
      var msg = (errInfo && errInfo.msg) ? errInfo.msg : (errDetail || errType || "Error de stream MPEG-TS");
      showFatalError("No se pudo decodificar el stream: " + msg);
    });

    created.attachMediaElement(video);
    created.load();
    tryStartPlayback();
  }

  function handleLoadCommand(cmd) {
    destroyPlayer();
    mirrorRetries = 0;
    currentLoad = cmd;
    endedHandled = false;
    fatalError = null;
    isBuffering = true;

    applyDisplayPrefs(cmd.aspectFit, cmd.subSize, cmd.subColor, cmd.subBg);
    var reqRate = (typeof cmd.playbackRate === "number" && !cmd.isScreenMirror && cmd.mode !== "mpegts_live")
      ? cmd.playbackRate
      : 1.0;
    applyPlaybackRate(reqRate);

    osdTitle.textContent = cmd.title || "Castly";
    spinnerText.textContent = cmd.isScreenMirror ? "Conectando pantalla…" : "Cargando video…";
    spinner.classList.remove("hidden");
    showView(playerView);
    showOsd(false);

    if (cmd.subtitlesUrl) {
      attachSubtitles(cmd.subtitlesUrl);
    }

    if ((cmd.mode === "mpegts_vod" || cmd.mode === "mpegts_live") && !mseSupported && nativeHlsSupported && cmd.hlsUrl) {
      usingNativeHls = true;
      video.src = cmd.hlsUrl;
      video.load();
      tryStartPlayback();
    } else if (cmd.mode === "mpegts_vod" || cmd.mode === "mpegts_live") {
      startMpegTsPlayback(cmd);
    } else {
      video.src = cmd.url;
      video.load();
      tryStartPlayback();
    }
    reportState();
  }

  function handleStopCommand() {
    destroyPlayer();
    currentLoad = null;
    showView(standbyView);
    reportState();
  }

  function handleRemoteDisconnect(reason) {
    polling = false;
    clearTimeout(pollTimer);
    if (pollXhr) {
      try { pollXhr.abort(); } catch (e) {}
      pollXhr = null;
    }
    stopStateTimer();
    destroyPlayer();
    currentLoad = null;
    clearSession();
    setPairError(reason || "");
    showView(pairView);
    pinInput.value = "";
    pinInput.focus();
  }

  function processCommand(cmd) {
    if (!cmd || !cmd.type) return;
    switch (cmd.type) {
      case "load":
        handleLoadCommand(cmd);
        break;
      case "play":
        if (currentLoad) {
          var p = video.play();
          if (p && typeof p.catch === "function") p.catch(function () {});
          showOsd(false);
        }
        break;
      case "pause":
        if (currentLoad) {
          video.pause();
          showOsd(true);
        }
        break;
      case "seek":
        if (currentLoad && currentLoad.mode === "native" && typeof cmd.positionMs === "number") {
          try {
            video.currentTime = Math.max(0, cmd.positionMs / 1000);
          } catch (e) {}
          showOsd(false);
          reportState();
        }
        break;
      case "volume":
        if (typeof cmd.level === "number") {
          try {
            video.volume = Math.max(0, Math.min(1, cmd.level / 100));
          } catch (e) {}
          reportState();
        }
        break;
      case "mute":
        desiredMuted = !!cmd.muted;
        try {
          video.muted = desiredMuted;
        } catch (e) {}
        if (!desiredMuted) unmuteBanner.classList.add("hidden");
        updateButtonsText();
        reportState();
        break;
      case "rate":
        if (typeof cmd.rate === "number") {
          applyPlaybackRate(cmd.rate);
        }
        break;
      case "display":
        applyDisplayPrefs(cmd.aspectFit, cmd.subSize, cmd.subColor, cmd.subBg);
        break;
      case "stop":
        handleStopCommand();
        break;
      case "disconnect":
        handleRemoteDisconnect(cmd.reason || "Desconectado desde Castly.");
        break;
    }
  }

  var pollTimer = null;

  function pollLoop() {
    if (!polling || !authToken) return;
    pollXhr = httpJson("GET", "/tv/poll?since=" + encodeURIComponent(String(lastSeq)), null, authToken, 20000, function (status, data) {
      pollXhr = null;
      if (!polling) return;
      if (status === 401 || status === 403) {
        handleRemoteDisconnect("Desconectado de Castly.");
        return;
      }
      if (status === 200 && data) {
        pollBackoffMs = 500;
        if (typeof data.seq === "number" && data.seq > lastSeq) {
          lastSeq = data.seq;
        }
        if (Array.isArray(data.commands)) {
          for (var i = 0; i < data.commands.length; i++) {
            var cmd = data.commands[i];
            if (cmd && typeof cmd.seq === "number" && cmd.seq > lastSeq) {
              lastSeq = cmd.seq;
            }
            // Un comando que falla no puede cortar la escucha: la tele quedaría «conectada» sin recibir nada más
            try {
              processCommand(cmd);
            } catch (e) {
              if (window.console) console.error("Comando " + (cmd && cmd.type), e);
            }
          }
        }
        pollLoop();
        return;
      }
      pollTimer = setTimeout(pollLoop, pollBackoffMs);
      pollBackoffMs = Math.min(4000, pollBackoffMs * 2);
    });
  }

  function enterConnected(token, name) {
    saveSession(token, name);
    setPairError("");
    lastSeq = 0;
    polling = true;
    showView(standbyView);
    if (activateBtn) activateBtn.focus();
    startStateTimer();
    reportState();
    pollLoop();
  }

  function performPair(body) {
    pairSubmit.disabled = true;
    setPairError("");
    httpJson("POST", "/tv/pair", body, null, 8000, function (status, data) {
      pairSubmit.disabled = false;
      if (status === 200 && data && data.ok && data.token) {
        enterConnected(data.token, data.deviceName);
      } else {
        var msg = (data && data.message) ? data.message : "No se pudo conectar con Castly.";
        setPairError(msg);
        showView(pairView);
        pinInput.focus();
      }
    });
  }

  video.addEventListener("playing", function () {
    isBuffering = false;
    endedHandled = false;
    spinner.classList.add("hidden");
    applyPlaybackRate(desiredRate);
    showOsd(false);
    reportState();
  });

  video.addEventListener("pause", function () {
    if (!endedHandled && currentLoad) {
      showOsd(true);
      reportState();
    }
  });

  video.addEventListener("waiting", function () {
    if (currentLoad && !endedHandled && !fatalError) {
      isBuffering = true;
      spinnerText.textContent = "Cargando…";
      spinner.classList.remove("hidden");
      reportState();
    }
  });

  video.addEventListener("seeked", function () {
    if (currentLoad) reportState();
  });

  video.addEventListener("volumechange", function () {
    updateButtonsText();
    if (currentLoad) reportState();
  });

  video.addEventListener("ended", function () {
    if (!currentLoad || currentLoad.mode === "mpegts_live") return;
    endedHandled = true;
    isBuffering = false;
    spinner.classList.add("hidden");
    showOsd(true);
    reportState();
  });

  video.addEventListener("error", function () {
    if (!currentLoad || (currentLoad.mode !== "native" && !usingNativeHls)) return;
    showFatalError("El navegador no pudo abrir este archivo o formato de video.");
  });

  pairForm.addEventListener("submit", function (ev) {
    ev.preventDefault();
    markInteracted(false);
    var pin = (pinInput.value || "").replace(/\D/g, "");
    if (pin.length !== 4) {
      setPairError("Ingresá los 4 dígitos mostrados en Castly.");
      pinInput.focus();
      return;
    }
    performPair({ pin: pin });
  });

  pinInput.addEventListener("input", function () {
    pinInput.value = pinInput.value.replace(/\D/g, "").slice(0, 4);
  });

  activateBtn.addEventListener("click", function () {
    markInteracted(true);
  });

  disconnectBtn.addEventListener("click", function () {
    if (authToken) {
      httpJson("POST", "/tv/disconnect", {}, authToken, 2000, function () {});
    }
    handleRemoteDisconnect("");
  });

  unmuteBanner.addEventListener("click", function () {
    markInteracted(false);
    reportState();
  });

  osdMuteBtn.addEventListener("click", function () {
    userInteracted = true;
    desiredMuted = !video.muted;
    try {
      video.muted = desiredMuted;
    } catch (e) {}
    if (!desiredMuted) unmuteBanner.classList.add("hidden");
    updateButtonsText();
    showOsd(false);
    reportState();
  });

  osdFsBtn.addEventListener("click", function () {
    userInteracted = true;
    toggleFullscreen();
    showOsd(false);
  });

  playerView.addEventListener("mousemove", function () {
    if (currentLoad) showOsd(false);
  });

  playerView.addEventListener("touchstart", function () {
    if (currentLoad) showOsd(false);
  });

  document.addEventListener("fullscreenchange", updateButtonsText);
  document.addEventListener("webkitfullscreenchange", updateButtonsText);

  document.addEventListener("keydown", function (ev) {
    if (playerView.classList.contains("hidden")) return;
    var key = ev.key || "";
    var active = document.activeElement;
    if ((key === "Enter" || key === " ") && active && (active.tagName === "BUTTON" || active.tagName === "INPUT")) {
      return;
    }
    if (key === "MediaPlayPause" || key === " " || key === "Enter" || key === "k" || key === "K") {
      ev.preventDefault();
      userInteracted = true;
      if (video.paused) {
        var p = video.play();
        if (p && typeof p.catch === "function") p.catch(function () {});
        showOsd(false);
      } else {
        video.pause();
        showOsd(true);
      }
      reportState();
    } else if (key === "ArrowLeft" && currentLoad && currentLoad.mode === "native") {
      ev.preventDefault();
      try { video.currentTime = Math.max(0, (video.currentTime || 0) - 10); } catch (e) {}
      showOsd(false);
      reportState();
    } else if (key === "ArrowRight" && currentLoad && currentLoad.mode === "native") {
      ev.preventDefault();
      try { video.currentTime = (video.currentTime || 0) + 10; } catch (e) {}
      showOsd(false);
      reportState();
    } else if (key === "f" || key === "F") {
      ev.preventDefault();
      toggleFullscreen();
      showOsd(false);
    } else if (key === "m" || key === "M") {
      ev.preventDefault();
      osdMuteBtn.click();
    }
  });

  // Al recargar o cambiar de pestaña no se avisa que se fue: boot() retoma la sesión guardada, y si la tele se
  // cerró de verdad, el celular lo nota cuando deja de recibir su estado.

  function boot() {
    var path = window.location.pathname || "/";
    if (path.indexOf("/tv/") === 0 && path.indexOf("/tv/assets/") !== 0) {
      var token = path.slice(4);
      if (token && token.indexOf("/") < 0 && token !== "pair" && token !== "poll" && token !== "state" && token !== "disconnect") {
        if (window.history && window.history.replaceState) {
          window.history.replaceState(null, "", "/tv");
        }
        performPair({ token: token });
        return;
      }
    }

    var savedToken = null;
    var savedName = null;
    try {
      savedToken = sessionStorage.getItem(TOKEN_KEY);
      savedName = sessionStorage.getItem(NAME_KEY);
    } catch (e) {}

    if (savedToken) {
      httpJson("POST", "/tv/state", { state: "STOPPED", status: "OK", mse: mseSupported, nativeHls: nativeHlsSupported }, savedToken, 3000, function (status) {
        if (status === 200) {
          enterConnected(savedToken, savedName);
        } else {
          clearSession();
          showView(pairView);
          pinInput.focus();
        }
      });
      return;
    }

    showView(pairView);
    pinInput.focus();
  }

  boot();
})();
