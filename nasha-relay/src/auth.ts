/**
 * Authentication & cryptographic helpers for nasha-relay.
 * - Rejects credentials passed in URL query strings.
 * - Generates CSPRNG device/app tokens and 6-char pairing codes.
 * - Stores only SHA-256 hashes (never plaintext tokens) in Durable Object storage.
 * - Uses constant-time comparison to prevent timing side-channels.
 */

const FORBIDDEN_QUERY_PARAMS = new Set([
  "token",
  "ticket",
  "secret",
  "devicetoken",
  "apptoken",
  "devicesecret",
  "apikey",
  "key",
  "auth",
  "authorization",
]);

const PAIRING_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no ambiguous 0/O/1/I

export function hasCredentialsInUrl(url: URL): boolean {
  for (const [k] of url.searchParams.entries()) {
    if (FORBIDDEN_QUERY_PARAMS.has(k.toLowerCase())) return true;
  }
  return false;
}

export function extractHeaderToken(request: Request): string {
  const auth = request.headers.get("Authorization") ?? "";
  const m = auth.match(/^Bearer\s+(.+)$/i);
  if (m && m[1]) return m[1].trim();
  const explicit = request.headers.get("X-Nasha-Token") ?? "";
  return explicit.trim();
}

export function isValidDeviceId(deviceId: string): boolean {
  return /^[a-zA-Z0-9][a-zA-Z0-9_-]{3,63}$/.test(deviceId);
}

export function generateOpaqueToken(byteLength: number = 32): string {
  const bytes = new Uint8Array(byteLength);
  crypto.getRandomValues(bytes);
  let hex = "";
  for (let i = 0; i < bytes.length; i++) {
    hex += bytes[i].toString(16).padStart(2, "0");
  }
  return hex;
}

export function generatePairingCode(length: number = 6): string {
  const bytes = new Uint8Array(length);
  crypto.getRandomValues(bytes);
  let code = "";
  for (let i = 0; i < length; i++) {
    code += PAIRING_ALPHABET[bytes[i] % PAIRING_ALPHABET.length];
  }
  return code;
}

export function normalizePairingCode(raw: string): string {
  return raw.trim().toUpperCase().replace(/[^A-Z0-9]/g, "");
}

export async function hashSecret(secret: string, pepper: string = ""): Promise<string> {
  const data = new TextEncoder().encode(pepper ? `${pepper}:${secret}` : secret);
  const digest = await crypto.subtle.digest("SHA-256", data);
  const bytes = new Uint8Array(digest);
  let hex = "";
  for (let i = 0; i < bytes.length; i++) {
    hex += bytes[i].toString(16).padStart(2, "0");
  }
  return hex;
}

export function timingSafeEqualHex(a: string, b: string): boolean {
  if (a.length !== b.length || a.length === 0) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

export async function verifySecretHash(
  candidate: string,
  expectedHash: string,
  pepper: string = ""
): Promise<boolean> {
  if (!candidate || !expectedHash) return false;
  const candidateHash = await hashSecret(candidate, pepper);
  return timingSafeEqualHex(candidateHash, expectedHash);
}
