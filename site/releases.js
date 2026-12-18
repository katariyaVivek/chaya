/*
 * The newest release of each Chaya from GitHub's list of releases, and a file's size as a person reads it. No DOM, so
 * site/test can check it with plain Node.
 */

/** From GitHub's list of releases, the newest of each app that carries its file. */
export function newest(releases) {
  const pick = (tag, file) => {
    for (const r of releases) {
      if (r.draft || r.prerelease || !tag.test(r.tag_name)) continue;
      const asset = (r.assets || []).find((a) => file.test(a.name));
      if (asset) {
        return {
          version: r.tag_name.replace(/^(windows-)?v/, ''),
          url: asset.browser_download_url,
          size: asset.size,
          notes: r.html_url,
        };
      }
    }
    return null;
  };
  return {
    android: pick(/^v\d/, /^app-release\.apk$/),
    windows: pick(/^windows-v\d/, /^Chaya-Windows-.+-setup\.exe$/),
  };
}

/** Bytes as a person reads them: 84 MB, 1.2 GB. */
export function readableSize(bytes) {
  if (!(bytes > 0)) return '';
  const mb = bytes / (1024 * 1024);
  return mb >= 1024 ? `${(mb / 1024).toFixed(1)} GB` : `${Math.round(mb)} MB`;
}

const attr = (s) => String(s).replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');

/**
 * The page with each app's newest release written in: its version (data-ver), its file (data-get), its notes
 * (data-notes) and its size (data-size). An app with no release found keeps what the page says. The Website workflow
 * does this as it publishes, so the page names the newest releases even with no script.
 */
export function stamp(html, latest) {
  let out = html;
  for (const os of ['android', 'windows']) {
    const r = latest?.[os];
    if (!r) continue;
    out = out
      .replace(new RegExp(`(data-ver="${os}">)[^<]*`, 'g'), (_, open) => open + attr(r.version))
      .replace(new RegExp(`(data-size="${os}">)[^<]*`, 'g'), (_, open) => open + attr(readableSize(r.size)))
      .replace(new RegExp(`href="[^"]*"(\\s+data-get="${os}")`, 'g'), (_, rest) => `href="${attr(r.url)}"${rest}`)
      .replace(new RegExp(`href="[^"]*"(\\s+data-notes="${os}")`, 'g'), (_, rest) => `href="${attr(r.notes)}"${rest}`);
  }
  return out;
}
