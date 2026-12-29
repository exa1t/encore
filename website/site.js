// The download buttons are written with the release they were made for. This points them at
// the newest one, so the page doesn't go stale when a version comes out.
{
  const show = (tag, asset) => {
    for (const a of document.querySelectorAll('[data-apk]')) a.href = asset.browser_download_url;
    for (const v of document.querySelectorAll('[data-version]')) v.textContent = tag.replace(/^v/, '');
    for (const f of document.querySelectorAll('[data-file]')) f.textContent = asset.name;
    for (const s of document.querySelectorAll('[data-size]')) s.textContent = Math.round(asset.size / 1e6);
  };
  fetch('https://api.github.com/repos/exa1t/encore/releases/latest')
    .then((r) => (r.ok ? r.json() : Promise.reject(r.status)))
    .then((r) => {
      const apk = r.assets.find((a) => /^Encore-[\d.]+-arm64\.apk$/.test(a.name));
      if (apk) show(r.tag_name, apk);
    })
    .catch(() => {}); // Offline or over GitHub's limit: the written links still work.
}
