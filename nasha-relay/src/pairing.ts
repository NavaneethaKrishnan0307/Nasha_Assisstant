/**
 * Pairing and credential record types shared between the Worker router
 * and the NashaRelay Durable Object (global pairing registry mode).
 */

export interface DeviceRecord {
  deviceId: string;
  deviceName: string;
  deviceTokenHash: string;
  appTokenHash: string | null;
  paired: boolean;
  revoked: boolean;
  createdAt: number;
  updatedAt: number;
  pairedAt: number | null;
}

export interface PairingCodeRecord {
  code: string;
  deviceId: string;
  deviceName: string;
  expiresAt: number;
  claimed: boolean;
  createdAt: number;
}

export interface PairStartRequest {
  deviceId: string;
  deviceName?: string;
}

export interface PairStartResponse {
  ok: true;
  deviceId: string;
  deviceName: string;
  pairingCode: string;
  expiresAt: number;
  deviceToken: string;
}

export interface PairClaimRequest {
  pairingCode: string;
  appLabel?: string;
}

export interface PairClaimResponse {
  ok: true;
  deviceId: string;
  deviceName: string;
  appToken: string;
  pairedAt: number;
  wsPath: string;
}

export interface PairRevokeRequest {
  deviceId: string;
}

export interface AuthVerifyRequest {
  deviceId: string;
  role: "device" | "app";
  token: string;
}

export interface AuthVerifyResponse {
  ok: boolean;
  deviceId?: string;
  deviceName?: string;
  error?: string;
}

export const DEFAULT_PAIRING_TTL_SECONDS = 300;
