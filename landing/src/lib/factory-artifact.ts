import type { SetupArtifactZip } from './factory';

/**
 * Sourcing of the factory-setup artifact for "setup via committed artifact" (local mode):
 * the newest agents-rel-* release of IstiN/dmtools-agents, its newest factory-setup-*.zip
 * asset, and its .sha256 sidecar. Everything is public and fetched WITHOUT a token, straight
 * from the browser (api.github.com serves permissive CORS; the assets endpoint with
 * Accept: application/octet-stream streams the raw bytes and follows the CDN redirect).
 */

const AGENTS_RELEASES_URL = 'https://api.github.com/repos/IstiN/dmtools-agents/releases?per_page=30';
const OCTET_STREAM = 'application/octet-stream';
const SETUP_ZIP_ASSET = /^factory-setup-\d+\.zip$/;

interface ReleaseAsset {
  name: string;
  size: number;
  url: string; // api.github.com assets URL — fetched with Accept: application/octet-stream
}

interface AgentsRelease {
  tag_name?: string;
  assets?: ReleaseAsset[];
}

function toHex(buffer: ArrayBuffer): string {
  return Array.from(new Uint8Array(buffer), (b) => b.toString(16).padStart(2, '0')).join('');
}

function toBase64(buffer: ArrayBuffer): string {
  const bytes = new Uint8Array(buffer);
  let binary = '';
  const CHUNK = 0x8000;
  for (let i = 0; i < bytes.length; i += CHUNK) {
    binary += String.fromCharCode(...bytes.subarray(i, i + CHUNK));
  }
  return btoa(binary);
}

/**
 * Downloads and verifies the newest factory-setup artifact:
 * 1. newest agents-rel-* release carrying a factory-setup-<ts>.zip asset (+ its .sha256 sidecar);
 * 2. zip bytes via the api.github.com assets endpoint (Accept: application/octet-stream);
 * 3. sidecar text (raw) — its hash field is cross-checked against the WebCrypto SHA-256 of the
 *    zip bytes; a mismatch is a hard error. The sidecar text is kept verbatim (it names the
 *    ORIGINAL asset filename; the factory fetch script compares hash fields only).
 */
export async function fetchSetupArtifact(fetchImpl: typeof fetch = fetch): Promise<SetupArtifactZip> {
  const listRes = await fetchImpl(AGENTS_RELEASES_URL, { headers: { Accept: 'application/vnd.github+json' } });
  if (!listRes.ok) {
    throw new Error(`Listing IstiN/dmtools-agents releases failed: HTTP ${listRes.status}`);
  }
  const releases = (await listRes.json()) as AgentsRelease[];
  const release = releases.find((r) => (r.tag_name ?? '').startsWith('agents-rel-')
    && (r.assets ?? []).some((a) => SETUP_ZIP_ASSET.test(a.name)));
  if (!release) {
    throw new Error('No agents-rel-* release of IstiN/dmtools-agents carries a factory-setup-*.zip asset.');
  }
  const zipAsset = release.assets!.find((a) => SETUP_ZIP_ASSET.test(a.name))!;
  const sidecarAsset = release.assets!.find((a) => a.name === `${zipAsset.name}.sha256`);
  if (!sidecarAsset) {
    throw new Error(`Release ${release.tag_name} has no ${zipAsset.name}.sha256 sidecar asset.`);
  }

  const [zipRes, sidecarRes] = await Promise.all([
    fetchImpl(zipAsset.url, { headers: { Accept: OCTET_STREAM } }),
    fetchImpl(sidecarAsset.url, { headers: { Accept: OCTET_STREAM } }),
  ]);
  if (!zipRes.ok) {
    throw new Error(`Downloading ${zipAsset.name} failed: HTTP ${zipRes.status}`);
  }
  if (!sidecarRes.ok) {
    throw new Error(`Downloading ${sidecarAsset.name} failed: HTTP ${sidecarRes.status}`);
  }
  const zipBuffer = await zipRes.arrayBuffer();
  const sidecar = await sidecarRes.text();

  const sha256 = toHex(await crypto.subtle.digest('SHA-256', zipBuffer));
  const sidecarHash = sidecar.trim().split(/\s+/)[0]?.toLowerCase() ?? '';
  if (!/^[0-9a-f]{64}$/.test(sidecarHash)) {
    throw new Error(`The ${sidecarAsset.name} sidecar does not contain a SHA-256 hash field.`);
  }
  if (sidecarHash !== sha256) {
    throw new Error(
      `SHA-256 mismatch for ${zipAsset.name}: sidecar ${sidecarHash} != computed ${sha256}. The setup artifact cannot be trusted — switch to download mode.`,
    );
  }

  return {
    name: zipAsset.name,
    releaseTag: release.tag_name!,
    size: zipBuffer.byteLength,
    sha256,
    sidecar,
    base64: toBase64(zipBuffer),
  };
}
