// Nuvio Boost Bridge Plugin (QuickJS / Hermes compatible — pure Promise chains, no async/await)
// Routes movie/episode lookups through the local Nuvio Boost Android companion app.

function getSettingsLayout() {
  return [
    {
      key: "baseUrl",
      title: "Boost Companion URL",
      type: "text",
      defaultValue: "http://127.0.0.1:8765",
      description: "Local address shown inside the Nuvio Boost companion app"
    }
  ];
}

function getBaseUrl() {
  try {
    if (typeof SCRAPER_SETTINGS !== "undefined" && SCRAPER_SETTINGS && SCRAPER_SETTINGS.baseUrl) {
      return String(SCRAPER_SETTINGS.baseUrl).replace(/\/+$/, "");
    }
  } catch (e) {}
  return "http://127.0.0.1:8765";
}

function getStreams(tmdbId, mediaType, season, episode) {
  var baseUrl = getBaseUrl();
  var normalizedType = (mediaType === "tv" || mediaType === "series") ? "series" : "movie";
  var streamId = normalizedType === "series" && season != null && episode != null
    ? ("tmdb:" + tmdbId + ":" + season + ":" + episode)
    : ("tmdb:" + tmdbId);
  var url = baseUrl + "/stream/" + normalizedType + "/" + encodeURIComponent(streamId) + ".json";

  return fetch(url)
    .then(function (res) {
      if (!res.ok) {
        return { streams: [] };
      }
      return res.json();
    })
    .then(function (data) {
      var list = (data && data.streams) ? data.streams : [];
      var out = [];
      for (var i = 0; i < list.length; i++) {
        var s = list[i];
        if (!s || !s.url) continue;
        out.push({
          name: s.name || "Boost Stream",
          title: s.title || s.name || "Boosted Stream",
          url: s.url,
          headers: (s.behaviorHints && s.behaviorHints.proxyHeaders && s.behaviorHints.proxyHeaders.request) || undefined,
          subtitles: s.subtitles || undefined
        });
      }
      return out;
    })
    .catch(function (err) {
      console.log("[NuvioBoost] Failed to contact companion app at " + baseUrl + ": " + err);
      return [];
    });
}

module.exports = {
  getStreams: getStreams,
  getSettingsLayout: getSettingsLayout
};
