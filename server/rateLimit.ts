import type { NextFunction, Request, Response } from 'express';

interface RateLimitBucket {
  hits: number[];
}

export interface RateLimitOptions {
  name: string;
  windowMs: number;
  maxRequests: number;
  message: string;
  keyGenerator?: (req: Request) => string;
  maxBuckets?: number;
}

function getClientIp(req: Request): string {
  return (req.ip || req.socket.remoteAddress || 'unknown').trim().slice(0, 80);
}

/**
 * Bounded in-memory sliding-window rate limiter.
 * Periodically prunes expired buckets so memory stays capped under bursts.
 */
export function createRateLimiter(options: RateLimitOptions) {
  const buckets = new Map<string, RateLimitBucket>();
  const maxBuckets = options.maxBuckets ?? 5000;
  let lastPruneAt = Date.now();

  const prune = (now: number) => {
    const cutoff = now - options.windowMs;
    for (const [key, bucket] of buckets) {
      const recent = bucket.hits.filter((ts) => ts > cutoff);
      if (recent.length === 0) {
        buckets.delete(key);
      } else {
        bucket.hits = recent;
      }
    }
    if (buckets.size > maxBuckets) {
      const overflow = buckets.size - maxBuckets;
      let removed = 0;
      for (const key of buckets.keys()) {
        buckets.delete(key);
        removed += 1;
        if (removed >= overflow) break;
      }
    }
    lastPruneAt = now;
  };

  return (req: Request, res: Response, next: NextFunction): void => {
    const now = Date.now();
    if (now - lastPruneAt >= options.windowMs || buckets.size > maxBuckets) {
      prune(now);
    }

    const rawKey = options.keyGenerator ? options.keyGenerator(req) : getClientIp(req);
    const bucketKey = `${options.name}:${rawKey || 'unknown'}`;
    const cutoff = now - options.windowMs;
    const existing = buckets.get(bucketKey);
    const recentHits = existing ? existing.hits.filter((ts) => ts > cutoff) : [];

    if (recentHits.length >= options.maxRequests) {
      const oldest = recentHits[0];
      const retryAfterSec = Math.max(1, Math.ceil((oldest + options.windowMs - now) / 1000));
      res.setHeader('Retry-After', String(retryAfterSec));
      res.status(429).json({
        error: options.message,
        retryAfterSeconds: retryAfterSec,
      });
      return;
    }

    recentHits.push(now);
    buckets.set(bucketKey, { hits: recentHits });
    next();
  };
}

export function ipAndEmailKey(req: Request): string {
  const ip = getClientIp(req);
  const rawEmail = typeof req.body?.email === 'string' ? req.body.email.trim().toLowerCase() : '';
  return rawEmail ? `${ip}:${rawEmail.slice(0, 160)}` : ip;
}

export function webhookOwnerKey(req: Request, hashTag: (value: string) => string): string {
  const ip = getClientIp(req);
  const apiKeyHeader =
    typeof req.header('x-api-key') === 'string' ? req.header('x-api-key')!.trim().slice(0, 256) : '';
  const authHeader =
    typeof req.header('authorization') === 'string' ? req.header('authorization')!.trim() : '';
  const bearerKey = authHeader.toLowerCase().startsWith('bearer ')
    ? authHeader.slice(7).trim().slice(0, 256)
    : '';
  const apiKey = apiKeyHeader || bearerKey;
  return apiKey ? `${ip}:${hashTag(apiKey)}` : `${ip}:none`;
}
