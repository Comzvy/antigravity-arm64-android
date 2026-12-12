/**
 * Portable & encrypted Android BYOK profile bundle codec (`agy-byok-bundle-v1`)
 * and secure local config storage (`0600` on POSIX).
 *
 * Exact WebCrypto interoperability:
 * - KDF: PBKDF2-SHA256, 200000 iterations, 16-byte raw salt, UTF-8 passphrase -> 32-byte AES-256 key
 * - Cipher: AES-256-GCM, 12-byte IV, no AAD, 16-byte authentication tag appended to ciphertext
 *   (identical byte layout to `crypto.subtle.encrypt({ name: "AES-GCM", iv }, key, data)`)
 * - Inner plaintext JSON: `{"config": <config_json_v1_obj>, "slotMap": <optional_obj>}`
 */

import { execFileSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  isDangerousPropKey,
  migrateAndNormalizeConfig,
  sanitizeJsonTree,
  sanitizeSlotMap,
  validateUpstreamUrl,
} from './profile-store.mjs';

export { sanitizeJsonTree };

export const BUNDLE_FORMAT = 'agy-byok-bundle-v1';
export const BUNDLE_VERSION = 1;
export const BUNDLE_KDF = 'PBKDF2-SHA256';
export const BUNDLE_CIPHER = 'AES-256-GCM';
export const DEFAULT_PBKDF2_ITERATIONS = 200_000;
export const MIN_PBKDF2_ITERATIONS = 100_000;
export const MAX_PBKDF2_ITERATIONS = 2_000_000;
export const MAX_BUNDLE_BYTES = 2 * 1024 * 1024;
export const SALT_BYTES = 16;
export const IV_BYTES = 12;
export const TAG_BYTES = 16;
export const KEY_BYTES = 32;

const LOCAL_STATE_FORMAT = 'agy-byok-desktop-state-v1';

function isPlainObject(v) {
  return Boolean(v && typeof v === 'object' && !Array.isArray(v));
}

function decodeStrictBase64(str, fieldName) {
  if (typeof str !== 'string' || !str.trim()) {
    throw new Error(`Invalid bundle: missing base64 field "${fieldName}"`);
  }
  const cleaned = str.trim();
  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(cleaned) || cleaned.length % 4 !== 0) {
    throw new Error(`Invalid bundle: malformed base64 field "${fieldName}"`);
  }
  return Buffer.from(cleaned, 'base64');
}

function validateConfigShape(cfg) {
  if (!isPlainObject(cfg)) {
    throw new Error('Invalid config: expected a JSON object');
  }
  if (cfg.profiles !== undefined && !Array.isArray(cfg.profiles)) {
    throw new Error('Invalid config: "profiles" must be an array');
  }
  if (cfg.providers !== undefined && !isPlainObject(cfg.providers)) {
    throw new Error('Invalid config: "providers" must be an object');
  }
  const hasKnownKey =
    Array.isArray(cfg.profiles) ||
    isPlainObject(cfg.providers) ||
    typeof cfg.enabled === 'boolean' ||
    typeof cfg.activeProvider === 'string' ||
    typeof cfg.schemaVersion === 'number';
  if (!hasKnownKey) {
    throw new Error('Invalid config: missing profiles/providers fields');
  }
  if (Array.isArray(cfg.profiles)) {
    for (let i = 0; i < cfg.profiles.length; i++) {
      const p = cfg.profiles[i];
      if (!isPlainObject(p)) {
        throw new Error(`Invalid config: profiles[${i}] must be an object`);
      }
      if (p.models !== undefined && !Array.isArray(p.models)) {
        throw new Error(`Invalid config: profiles[${i}].models must be an array`);
      }
      if (typeof p.baseUrl === 'string' && p.baseUrl.trim()) {
        validateUpstreamUrl(p.baseUrl);
      }
    }
  }
  if (isPlainObject(cfg.providers)) {
    for (const [k, prov] of Object.entries(cfg.providers)) {
      if (isDangerousPropKey(k) || !isPlainObject(prov)) continue;
      if (typeof prov.baseUrl === 'string' && prov.baseUrl.trim()) {
        validateUpstreamUrl(prov.baseUrl);
      }
    }
  }
}

function extractConfigAndSlotMapFromInner(innerObj) {
  if (!isPlainObject(innerObj)) {
    throw new Error('Invalid bundle payload: expected JSON object');
  }
  // Canonical `{ config, slotMap }` or nested plaintext `agy-byok-bundle-v1`
  if (isPlainObject(innerObj.config)) {
    validateConfigShape(innerObj.config);
    return {
      config: migrateAndNormalizeConfig(innerObj.config),
      slotMap: sanitizeSlotMap(innerObj.slotMap || {}),
    };
  }
  // Raw `config_json_v1` fallback
  validateConfigShape(innerObj);
  return {
    config: migrateAndNormalizeConfig(innerObj),
    slotMap: {},
  };
}

/**
 * Builds a plaintext `agy-byok-bundle-v1` object.
 */
export function createPlainBundle({ config, slotMap = {}, exportedAt = new Date().toISOString() }) {
  const safeConfig = sanitizeJsonTree(config, 0);
  const safeSlotMap = sanitizeJsonTree(slotMap, 0);
  validateConfigShape(safeConfig);
  return {
    format: BUNDLE_FORMAT,
    version: BUNDLE_VERSION,
    encrypted: false,
    exportedAt: String(exportedAt),
    config: migrateAndNormalizeConfig(safeConfig),
    slotMap: sanitizeSlotMap(safeSlotMap),
  };
}

/**
 * Encrypts `{ config, slotMap }` into an `agy-byok-bundle-v1` envelope compatible
 * byte-for-byte with WebCrypto PBKDF2-SHA256 + AES-256-GCM.
 */
export function encryptBundle({
  config,
  slotMap = {},
  passphrase,
  exportedAt = new Date().toISOString(),
  iterations = DEFAULT_PBKDF2_ITERATIONS,
  salt = null,
  iv = null,
}) {
  const safeConfig = sanitizeJsonTree(config, 0);
  const safeSlotMap = sanitizeJsonTree(slotMap, 0);
  validateConfigShape(safeConfig);
  if (typeof passphrase !== 'string' || passphrase.length === 0) {
    throw new Error('Passphrase is required for encrypted bundle export');
  }
  if (!Number.isInteger(iterations) || iterations < MIN_PBKDF2_ITERATIONS || iterations > MAX_PBKDF2_ITERATIONS) {
    throw new Error(`Invalid PBKDF2 iterations: expected integer in [${MIN_PBKDF2_ITERATIONS}, ${MAX_PBKDF2_ITERATIONS}]`);
  }

  const saltBuf = salt ? (Buffer.isBuffer(salt) ? salt : Buffer.from(salt)) : crypto.randomBytes(SALT_BYTES);
  const ivBuf = iv ? (Buffer.isBuffer(iv) ? iv : Buffer.from(iv)) : crypto.randomBytes(IV_BYTES);
  if (saltBuf.length !== SALT_BYTES) {
    throw new Error(`Salt must be exactly ${SALT_BYTES} bytes`);
  }
  if (ivBuf.length !== IV_BYTES) {
    throw new Error(`IV must be exactly ${IV_BYTES} bytes`);
  }

  const innerPayload = {
    config: migrateAndNormalizeConfig(safeConfig),
    slotMap: sanitizeSlotMap(safeSlotMap),
  };
  const plaintext = Buffer.from(JSON.stringify(innerPayload), 'utf8');
  if (plaintext.length > MAX_BUNDLE_BYTES) {
    plaintext.fill(0);
    throw new Error(`Bundle payload exceeds maximum allowed size (${MAX_BUNDLE_BYTES} bytes)`);
  }
  const passBuf = Buffer.from(passphrase, 'utf8');
  let key = null;
  try {
    key = crypto.pbkdf2Sync(passBuf, saltBuf, iterations, KEY_BYTES, 'sha256');
    const cipher = crypto.createCipheriv('aes-256-gcm', key, ivBuf);
    const enc = Buffer.concat([cipher.update(plaintext), cipher.final()]);
    const tag = cipher.getAuthTag();
    const combined = Buffer.concat([enc, tag]);
    return {
      format: BUNDLE_FORMAT,
      version: BUNDLE_VERSION,
      encrypted: true,
      exportedAt: String(exportedAt),
      kdf: BUNDLE_KDF,
      iterations,
      salt: saltBuf.toString('base64'),
      cipher: BUNDLE_CIPHER,
      iv: ivBuf.toString('base64'),
      ciphertext: combined.toString('base64'),
    };
  } finally {
    passBuf.fill(0);
    plaintext.fill(0);
    if (key) key.fill(0);
  }
}

/**
 * Decrypts an encrypted `agy-byok-bundle-v1` envelope (WebCrypto ciphertext||16B_tag layout).
 */
export function decryptBundle(bundleObj, passphrase) {
  if (!isPlainObject(bundleObj)) {
    throw new Error('Invalid bundle: expected JSON object');
  }
  if (bundleObj.format !== BUNDLE_FORMAT) {
    throw new Error(`Unsupported bundle format: ${String(bundleObj.format || '(missing)')}`);
  }
  if (bundleObj.version !== BUNDLE_VERSION) {
    throw new Error(`Unsupported bundle version: ${String(bundleObj.version)}`);
  }
  if (bundleObj.encrypted !== true) {
    throw new Error('Bundle is not marked as encrypted');
  }
  if (bundleObj.kdf !== BUNDLE_KDF) {
    throw new Error(`Unsupported KDF: ${String(bundleObj.kdf || '(missing)')}`);
  }
  if (bundleObj.cipher !== BUNDLE_CIPHER) {
    throw new Error(`Unsupported cipher: ${String(bundleObj.cipher || '(missing)')}`);
  }
  const iterations = Number(bundleObj.iterations);
  if (!Number.isInteger(iterations) || iterations < MIN_PBKDF2_ITERATIONS || iterations > MAX_PBKDF2_ITERATIONS) {
    throw new Error(`Unsupported PBKDF2 iteration count: ${String(bundleObj.iterations)}`);
  }
  if (typeof passphrase !== 'string' || passphrase.length === 0) {
    throw new Error('Passphrase is required to decrypt this encrypted bundle');
  }

  const saltBuf = decodeStrictBase64(bundleObj.salt, 'salt');
  const ivBuf = decodeStrictBase64(bundleObj.iv, 'iv');
  const combinedBuf = decodeStrictBase64(bundleObj.ciphertext, 'ciphertext');
  if (saltBuf.length !== SALT_BYTES) {
    throw new Error(`Invalid bundle salt length: expected ${SALT_BYTES} bytes, got ${saltBuf.length}`);
  }
  if (ivBuf.length !== IV_BYTES) {
    throw new Error(`Invalid bundle IV length: expected ${IV_BYTES} bytes, got ${ivBuf.length}`);
  }
  if (combinedBuf.length < TAG_BYTES) {
    throw new Error('Invalid bundle ciphertext: shorter than 16-byte GCM auth tag');
  }
  if (combinedBuf.length > MAX_BUNDLE_BYTES + TAG_BYTES) {
    throw new Error(`Encrypted bundle payload exceeds maximum allowed size (${MAX_BUNDLE_BYTES} bytes)`);
  }

  const ciphertext = combinedBuf.subarray(0, combinedBuf.length - TAG_BYTES);
  const authTag = combinedBuf.subarray(combinedBuf.length - TAG_BYTES);
  const passBuf = Buffer.from(passphrase, 'utf8');
  let key = null;
  let plainBuf = null;
  let plaintextStr = '';
  try {
    key = crypto.pbkdf2Sync(passBuf, saltBuf, iterations, KEY_BYTES, 'sha256');
    const decipher = crypto.createDecipheriv('aes-256-gcm', key, ivBuf);
    decipher.setAuthTag(authTag);
    plainBuf = Buffer.concat([decipher.update(ciphertext), decipher.final()]);
    if (plainBuf.length > MAX_BUNDLE_BYTES) {
      const sizeErr = new Error(`Decrypted bundle payload exceeds maximum allowed size (${MAX_BUNDLE_BYTES} bytes)`);
      sizeErr.code = 'ERR_BUNDLE_TOO_LARGE';
      throw sizeErr;
    }
    plaintextStr = plainBuf.toString('utf8');
  } catch (err) {
    if (err && err.code === 'ERR_BUNDLE_TOO_LARGE') throw err;
    throw new Error('Decryption failed: wrong passphrase or corrupted bundle');
  } finally {
    passBuf.fill(0);
    if (plainBuf) plainBuf.fill(0);
    if (key) key.fill(0);
  }

  let parsedInner;
  try {
    parsedInner = sanitizeJsonTree(JSON.parse(plaintextStr), 0);
  } catch (err) {
    if (err && err.message === 'Bundle nesting depth exceeded') throw err;
    throw new Error('Decrypted bundle payload is not valid JSON');
  }
  return extractConfigAndSlotMapFromInner(parsedInner);
}

/**
 * Parses an imported JSON string or object:
 * - Encrypted `agy-byok-bundle-v1` (decrypts using `passphrase`)
 * - Plaintext `agy-byok-bundle-v1`
 * - Local desktop state file (`agy-byok-desktop-state-v1`)
 * - Raw Android `config_json_v1`
 */
export function parseImportInput(rawTextOrObj, passphrase = '') {
  let obj;
  if (typeof rawTextOrObj === 'string') {
    if (Buffer.byteLength(rawTextOrObj, 'utf8') > MAX_BUNDLE_BYTES) {
      throw new Error(`Input bundle exceeds maximum allowed size (${MAX_BUNDLE_BYTES} bytes)`);
    }
    const trimmed = rawTextOrObj.trim();
    if (!trimmed) throw new Error('Input bundle is empty');
    try {
      obj = JSON.parse(trimmed);
    } catch (err) {
      throw new Error(`Input is not valid JSON: ${err.message}`);
    }
  } else if (isPlainObject(rawTextOrObj)) {
    obj = rawTextOrObj;
  } else {
    throw new Error('Expected a JSON string or object');
  }

  if (!isPlainObject(obj)) {
    throw new Error('Bundle root must be a JSON object');
  }
  obj = sanitizeJsonTree(obj, 0);

  if (obj.format === BUNDLE_FORMAT) {
    if (obj.version !== BUNDLE_VERSION) {
      throw new Error(`Unsupported bundle version: ${String(obj.version)}`);
    }
    if (obj.encrypted === true) {
      const dec = decryptBundle(obj, passphrase);
      return {
        config: dec.config,
        slotMap: dec.slotMap,
        sourceFormat: BUNDLE_FORMAT,
        encrypted: true,
        exportedAt: typeof obj.exportedAt === 'string' ? obj.exportedAt : '',
      };
    }
    if (obj.encrypted === false) {
      if (!isPlainObject(obj.config)) {
        throw new Error('Plaintext bundle is missing "config" object');
      }
      validateConfigShape(obj.config);
      return {
        config: migrateAndNormalizeConfig(obj.config),
        slotMap: sanitizeSlotMap(obj.slotMap || {}),
        sourceFormat: BUNDLE_FORMAT,
        encrypted: false,
        exportedAt: typeof obj.exportedAt === 'string' ? obj.exportedAt : '',
      };
    }
    throw new Error('Bundle is missing boolean "encrypted" field');
  }

  if (obj.format === LOCAL_STATE_FORMAT) {
    if (!isPlainObject(obj.config)) {
      throw new Error('Invalid desktop state: missing "config" object');
    }
    validateConfigShape(obj.config);
    return {
      config: migrateAndNormalizeConfig(obj.config),
      slotMap: sanitizeSlotMap(obj.slotMap || {}),
      sourceFormat: LOCAL_STATE_FORMAT,
      encrypted: false,
      exportedAt: typeof obj.updatedAt === 'string' ? obj.updatedAt : '',
    };
  }

  if (obj.format !== undefined && obj.format !== null && obj.format !== '') {
    throw new Error(`Unsupported bundle format: ${String(obj.format)}`);
  }

  // Raw config_json_v1
  validateConfigShape(obj);
  return {
    config: migrateAndNormalizeConfig(obj),
    slotMap: {},
    sourceFormat: 'raw-config',
    encrypted: false,
    exportedAt: '',
  };
}

export function isEncryptedBundleObject(obj) {
  return Boolean(isPlainObject(obj) && obj.format === BUNDLE_FORMAT && obj.encrypted === true);
}

export function getDefaultConfigPath() {
  if (process.env.AGY_BYOK_CONFIG_PATH && process.env.AGY_BYOK_CONFIG_PATH.trim()) {
    return path.resolve(process.env.AGY_BYOK_CONFIG_PATH.trim());
  }
  if (process.env.AGY_BYOK_CONFIG_DIR && process.env.AGY_BYOK_CONFIG_DIR.trim()) {
    return path.join(path.resolve(process.env.AGY_BYOK_CONFIG_DIR.trim()), 'config.json');
  }
  if (process.platform === 'win32' && process.env.APPDATA) {
    return path.join(process.env.APPDATA, 'agy-desktop-byok', 'config.json');
  }
  const xdg = process.env.XDG_CONFIG_HOME && process.env.XDG_CONFIG_HOME.trim();
  const baseDir = xdg ? path.resolve(xdg) : path.join(os.homedir(), '.config');
  return path.join(baseDir, 'agy-desktop-byok', 'config.json');
}

const WINDOWS_SECRET_DIR_BASENAMES = new Set(['agy-remote-byok', 'agy-desktop-byok']);

function enforcePosixMode(targetPath, mode) {
  if (process.platform === 'win32') return;
  try {
    fs.chmodSync(targetPath, mode);
  } catch {
    // Ignore on filesystems that do not support POSIX chmod (e.g. FUSE/vfat)
  }
}

/**
 * Resolves the ACL principal for the current interactive user (`DOMAIN\\user` or `user`).
 * Passed as a single argv element to `execFileSync('icacls', ...)` so spaces in usernames work.
 */
export function windowsAclPrincipal() {
  if (process.platform !== 'win32') return '';
  const user = process.env.USERNAME || '';
  const domain = process.env.USERDOMAIN || '';
  if (!user) return '';
  return domain ? `${domain}\\${user}` : user;
}

/**
 * Applies a user-only NTFS DACL via `icacls` (no `cmd /c`, no shell string).
 * Directories receive `(OI)(CI)(F)` inheritance; files receive `(F)`.
 */
export function enforceWindowsUserOnlyAcl(targetPath, { directory = false } = {}) {
  if (process.platform !== 'win32' || !targetPath) return false;
  const principal = windowsAclPrincipal();
  if (!principal) return false;
  try {
    execFileSync(
      'icacls',
      [
        targetPath,
        '/inheritance:r',
        '/grant:r',
        directory ? `${principal}:(OI)(CI)(F)` : `${principal}:(F)`,
      ],
      { stdio: 'ignore', windowsHide: true, timeout: 15000 },
    );
    return true;
  } catch {
    return false;
  }
}

function hardenSecretFile(filePath) {
  enforcePosixMode(filePath, 0o600);
  enforceWindowsUserOnlyAcl(filePath, { directory: false });
}

function ensureParentDir(dir, { chmodDedicated = false } = {}) {
  const firstCreated = fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  if (firstCreated) {
    // Only apply 0700 to directories we actually created; never mutate pre-existing $HOME or /tmp
    const stopAt = path.resolve(firstCreated);
    let cur = path.resolve(dir);
    for (let depth = 0; depth < 64; depth++) {
      enforcePosixMode(cur, 0o700);
      if (cur === stopAt) break;
      const parent = path.dirname(cur);
      if (parent === cur) break;
      cur = parent;
    }
    enforceWindowsUserOnlyAcl(dir, { directory: true });
  } else if (chmodDedicated && WINDOWS_SECRET_DIR_BASENAMES.has(path.basename(path.resolve(dir)))) {
    enforcePosixMode(dir, 0o700);
    enforceWindowsUserOnlyAcl(dir, { directory: true });
  }
}

function writeAtomicSecretText(resolved, data, { chmodDedicated = false } = {}) {
  const dir = path.dirname(resolved);
  ensureParentDir(dir, { chmodDedicated });
  const tmpPath = `${resolved}.tmp.${process.pid}.${crypto.randomBytes(12).toString('hex')}`;
  let createdTmp = false;
  try {
    fs.writeFileSync(tmpPath, data, { encoding: 'utf8', mode: 0o600, flag: 'wx' });
    createdTmp = true;
    // Harden temp file BEFORE renameSync: on win32 rename replaces the destination inode
    // and drops any previous ACL on `resolved`.
    hardenSecretFile(tmpPath);
    fs.renameSync(tmpPath, resolved);
    createdTmp = false;
    hardenSecretFile(resolved);
  } catch (err) {
    if (createdTmp) {
      try {
        fs.unlinkSync(tmpPath);
      } catch {
        // ignore cleanup error
      }
    }
    throw err;
  }
  return resolved;
}

/**
 * Atomically writes the local desktop BYOK state (`config` + `slotMap`) with
 * `0600` file permissions and `0700` on newly created parent directories (or the
 * dedicated `agy-desktop-byok` directory) without altering pre-existing shared dirs.
 */
export function saveStoredState(filePath, { config, slotMap = {} }) {
  const resolved = path.resolve(filePath || getDefaultConfigPath());
  const safeConfig = sanitizeJsonTree(config, 0);
  const safeSlotMap = sanitizeJsonTree(slotMap, 0);
  const payload = {
    format: LOCAL_STATE_FORMAT,
    version: 1,
    updatedAt: new Date().toISOString(),
    config: migrateAndNormalizeConfig(safeConfig),
    slotMap: sanitizeSlotMap(safeSlotMap),
  };
  const data = `${JSON.stringify(payload, null, 2)}\n`;
  return writeAtomicSecretText(resolved, data, { chmodDedicated: true });
}

/**
 * Writes an arbitrary secret-bearing JSON file (e.g., exported bundle) atomically with `0600`.
 */
export function writeSecretJsonFile(filePath, obj) {
  const resolved = path.resolve(filePath);
  const data = `${JSON.stringify(obj, null, 2)}\n`;
  return writeAtomicSecretText(resolved, data, { chmodDedicated: false });
}

/**
 * Loads stored state from disk (supports local state wrapper, plaintext bundle, or raw config).
 * Returns `{ config, slotMap, exists, filePath, mtimeMs, size, ino }`.
 */
export function loadStoredState(filePath) {
  const resolved = path.resolve(filePath || getDefaultConfigPath());
  if (!fs.existsSync(resolved)) {
    return {
      config: migrateAndNormalizeConfig({}),
      slotMap: {},
      exists: false,
      filePath: resolved,
      mtimeMs: 0,
      size: 0,
      ino: 0,
    };
  }
  const stat = fs.statSync(resolved);
  if (stat.size > MAX_BUNDLE_BYTES) {
    throw new Error(`Stored config file exceeds maximum allowed size (${MAX_BUNDLE_BYTES} bytes): ${resolved}`);
  }
  const raw = fs.readFileSync(resolved, 'utf8');
  const parsed = parseImportInput(raw);
  return {
    config: parsed.config,
    slotMap: parsed.slotMap,
    exists: true,
    filePath: resolved,
    mtimeMs: stat.mtimeMs,
    size: stat.size,
    ino: stat.ino,
  };
}
