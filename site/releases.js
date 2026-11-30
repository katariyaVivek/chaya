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
