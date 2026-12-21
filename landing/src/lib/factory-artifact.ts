import type { SetupArtifactPack, SetupArtifactZip } from './factory';

/**
 * Sourcing of the factory-setup artifact for "setup via committed artifact" (local mode):
 * the newest agents-rel-* release of IstiN/dmtools-agents, its newest factory-setup-*.zip
 * asset, and its .sha256 sidecar. Everything is public and fetched WITHOUT a token, straight
 * from the browser (api.github.com serves permissive CORS; the assets endpoint with
 * Accept: application/octet-stream streams the raw bytes and follows the CDN redirect).
 * The same release's catalog.json + the four leg agent packs (bug_development,
 * story_development, pr_review, pr_rework) are fetched and sidecar-verified too, so the
 * generated factory runs on committed packs from the first commit.
 */

const AGENTS_RELEASES_URL = 'https://api.github.com/repos/IstiN/dmtools-agents/releases?per_page=30';
const OCTET_STREAM = 'application/octet-stream';
const SETUP_ZIP_ASSET = /^factory-setup-\d+\.zip$/;
export const SETUP_PACK_CATALOG = 'catalog.json';
export const LEG_PACK_AGENTS = ['bug_development', 'story_development', 'pr_review', 'pr_rework'] as const;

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

/** Verifies a release asset against its .sha256 sidecar (hash-field compare — rename tolerant). */
async function fetchVerifiedAsset(
  fetchImpl: typeof fetch,
  asset: ReleaseAsset,
  sidecarAsset: ReleaseAsset,
): Promise<{ base64: string; sidecar: string; sha256: string; size: number }> {
  const [assetRes, sidecarRes] = await Promise.all([
    fetchImpl(asset.url, { headers: { Accept: OCTET_STREAM } }),
    fetchImpl(sidecarAsset.url, { headers: { Accept: OCTET_STREAM } }),
  ]);
  if (!assetRes.ok) {
    throw new Error(`Downloading ${asset.name} failed: HTTP ${assetRes.status}`);
  }
  if (!sidecarRes.ok) {
    throw new Error(`Downloading ${sidecarAsset.name} failed: HTTP ${sidecarRes.status}`);
  }
  const buffer = await assetRes.arrayBuffer();
  const sidecar = await sidecarRes.text();
  const sha256 = toHex(await crypto.subtle.digest('SHA-256', buffer));
  const sidecarHash = sidecar.trim().split(/\s+/)[0]?.toLowerCase() ?? '';
  if (!/^[0-9a-f]{64}$/.test(sidecarHash)) {
    throw new Error(`The ${sidecarAsset.name} sidecar does not contain a SHA-256 hash field.`);
  }
  if (sidecarHash !== sha256) {
    throw new Error(
      `SHA-256 mismatch for ${asset.name}: sidecar ${sidecarHash} != computed ${sha256}. The artifact cannot be trusted — switch to download mode.`,
    );
  }
  return { base64: toBase64(buffer), sidecar, sha256, size: buffer.byteLength };
}

/**
 * Downloads and verifies the newest factory-setup artifact plus the leg agent packs:
 * 1. newest agents-rel-* release carrying a factory-setup-<ts>.zip asset (+ its .sha256 sidecar);
 * 2. zip bytes via the api.github.com assets endpoint (Accept: application/octet-stream);
 * 3. sidecar text (raw) — its hash field is cross-checked against the WebCrypto SHA-256 of the
 *    zip bytes; a mismatch is a hard error. The sidecar text is kept verbatim (it names the
 *    ORIGINAL asset filename; the factory fetch script compares hash fields only).
 * 4. catalog.json + the four leg agent packs of the SAME release: versions resolved from the
 *    catalog content, each pack zip + sidecar downloaded and hash-verified the same way.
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
  const assets = release.assets!;
  const zipAsset = assets.find((a) => SETUP_ZIP_ASSET.test(a.name))!;
  const sidecarAsset = assets.find((a) => a.name === `${zipAsset.name}.sha256`);
  if (!sidecarAsset) {
    throw new Error(`Release ${release.tag_name} has no ${zipAsset.name}.sha256 sidecar asset.`);
  }

  const verified = await fetchVerifiedAsset(fetchImpl, zipAsset, sidecarAsset);

  const catalogAsset = assets.find((a) => a.name === SETUP_PACK_CATALOG);
  if (!catalogAsset) {
    throw new Error(`Release ${release.tag_name} has no ${SETUP_PACK_CATALOG} asset.`);
  }
  const catalogRes = await fetchImpl(catalogAsset.url, { headers: { Accept: OCTET_STREAM } });
  if (!catalogRes.ok) {
    throw new Error(`Downloading ${SETUP_PACK_CATALOG} failed: HTTP ${catalogRes.status}`);
  }
  const catalog = await catalogRes.text();
  let versions: Record<string, string>;
  try {
    versions = JSON.parse(catalog) as Record<string, string>;
  } catch {
    throw new Error(`The ${SETUP_PACK_CATALOG} asset of ${release.tag_name} is not valid JSON.`);
  }

  const packs: SetupArtifactPack[] = [];
  for (const agent of LEG_PACK_AGENTS) {
    const version = versions[agent];
    if (!version) {
      throw new Error(`${SETUP_PACK_CATALOG} of ${release.tag_name} does not list a version for ${agent}.`);
    }
    const packName = `${agent}-${version}.zip`;
    const packAsset = assets.find((a) => a.name === packName);
    const packSidecar = assets.find((a) => a.name === `${packName}.sha256`);
    if (!packAsset || !packSidecar) {
      throw new Error(`Release ${release.tag_name} is missing ${packName} or its .sha256 sidecar asset.`);
    }
    const packVerified = await fetchVerifiedAsset(fetchImpl, packAsset, packSidecar);
    packs.push({ agent, version, base64: packVerified.base64, sidecar: packVerified.sidecar });
  }

  return {
    name: zipAsset.name,
    releaseTag: release.tag_name!,
    size: verified.size,
    sha256: verified.sha256,
    sidecar: verified.sidecar,
    base64: verified.base64,
    catalog,
    packs,
  };
}

