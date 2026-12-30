import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import type { Request, Response } from 'express';
import { createRateLimiter, webhookOwnerKey } from '../server/rateLimit.ts';
import { isOtpOrVerificationMessage, processIncomingSms } from '../server/smsProcessor.ts';
import { issueSessionToken, validateProductionSecrets, verifySessionToken } from '../server/cryptoVault.ts';

// 1. SMS filtering, OTP blocking, balance masking, and parenthesized sender parsing
{
  const otpResult = processIncomingSms(
    'CBE',
    'Your OTP verification code is 482910. Do not share this code with anyone.',
    {
      bankWhitelist: ['CBE'],
      hideAccountBalance: true,
      ignoreDebitsAndOtps: false,
    }
  );
  assert.equal(isOtpOrVerificationMessage('Your OTP verification code is 482910'), true);
  assert.equal(otpResult.creditApproved, false);
  assert.equal(otpResult.sanitizedMessage.includes('482910'), false);

  const creditResult = processIncomingSms(
    'CBE',
    'Dear Customer, you have received ETB 2,500.00 from (Abebe Kebede) Ref FT24099XYZ. Your Current Balance is ETB 48,120.50.',
    {
      bankWhitelist: ['CBE'],
      hideAccountBalance: true,
      ignoreDebitsAndOtps: true,
    }
  );
  assert.equal(creditResult.whitelisted, true);
  assert.equal(creditResult.creditApproved, true);
  assert.equal(creditResult.amount, 2500);
  assert.equal(creditResult.balanceMasked, true);
  assert.equal(creditResult.sanitizedMessage.includes('48,120.50'), false);
  assert.equal(creditResult.customerSender.includes('Abebe Kebede'), true);

  const blockedSender = processIncomingSms('RandomPhone', 'You received ETB 500.00', {
    bankWhitelist: ['CBE', 'Telebirr'],
    hideAccountBalance: true,
    ignoreDebitsAndOtps: false,
  });
  assert.equal(blockedSender.whitelisted, false);
  assert.match(blockedSender.filterReason, /whitelist|allowed/i);
}

// 2. Rate limiter allows up to limit and blocks overflow with 429 + Retry-After
{
  const limiter = createRateLimiter({
    name: 'test_limiter',
    windowMs: 60_000,
    maxRequests: 2,
    message: 'Too many requests',
  });

  const makeReq = () =>
    ({
      ip: '203.0.113.10',
      socket: { remoteAddress: '203.0.113.10' },
      body: {},
    }) as unknown as Request;

  const callLimiter = () => {
    let nextCalled = false;
    let statusCode = 200;
    const headers: Record<string, string> = {};
    let payload: unknown = null;
    const res = {
      setHeader: (k: string, v: string) => {
        headers[k.toLowerCase()] = v;
      },
      status: (code: number) => {
        statusCode = code;
        return res;
      },
      json: (body: unknown) => {
        payload = body;
        return res;
      },
    } as unknown as Response;
    limiter(makeReq(), res, () => {
      nextCalled = true;
    });
    return { nextCalled, statusCode, headers, payload };
  };

  assert.equal(callLimiter().nextCalled, true);
  assert.equal(callLimiter().nextCalled, true);
  const blocked = callLimiter();
  assert.equal(blocked.nextCalled, false);
  assert.equal(blocked.statusCode, 429);
  assert.ok(Number(blocked.headers['retry-after']) >= 1);
}

// 3. Database backup recovery and fail-closed corruption protection (isolated temp dir)
{
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'shoppay-store-test-'));
  const originalCwd = process.cwd();
  const dataDir = path.join(tmpDir, 'data');
  const dbFile = path.join(dataDir, 'shoppay-db.json');
  const bakFile = path.join(dataDir, 'shoppay-db.json.bak');

  try {
    process.chdir(tmpDir);
    const storeUrl = new URL('../server/store.ts', import.meta.url).href;
    const store = (await import(`${storeUrl}?case=1`)) as typeof import('../server/store.ts');

    const initialHealth = store.checkDatabaseHealth();
    assert.equal(initialHealth.ok, true);
    assert.equal(initialHealth.database, 'readable');

    // Write twice so backup is created from last-known-good primary file
    store.updateDb((db) => {
      db.sharedTelegram.botUsername = 'first_bot';
    });
    store.updateDb((db) => {
      db.sharedTelegram.botUsername = 'second_bot';
    });
    assert.equal(fs.existsSync(dbFile), true);
    assert.equal(fs.existsSync(bakFile), true);

    // Corrupt primary only -> fresh module instance must recover from backup
    fs.writeFileSync(dbFile, '{corrupted json', 'utf-8');
    const recoveredStore = (await import(`${storeUrl}?case=2`)) as typeof import('../server/store.ts');
    const recoveredHealth = recoveredStore.checkDatabaseHealth();
    assert.equal(recoveredHealth.ok, true);
    assert.equal(recoveredStore.getDb().sharedTelegram.botUsername, 'first_bot');

    // Corrupt BOTH primary and backup -> must fail closed instead of wiping data
    fs.writeFileSync(dbFile, '{bad primary', 'utf-8');
    fs.writeFileSync(bakFile, '{bad backup', 'utf-8');
    const brokenStore = (await import(`${storeUrl}?case=3`)) as typeof import('../server/store.ts');
    assert.throws(() => brokenStore.getDb(), /could not be read/i);
    assert.equal(brokenStore.checkDatabaseHealth().ok, false);
    assert.equal(brokenStore.checkDatabaseHealth().database, 'unreadable');
  } finally {
    process.chdir(originalCwd);
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

// 4. Multi-owner isolation: unique keys, independent shared-IP rate limits, and isolated updates
{
  const sharedIpLimiter = createRateLimiter({
    name: 'multi_owner_webhook',
    windowMs: 60_000,
    maxRequests: 2,
    keyGenerator: (req) => webhookOwnerKey(req, (key) => `tag_${key.slice(-6)}`),
    message: 'Rate limited',
  });

  const callWebhook = (headers: Record<string, string>) => {
    let nextCalled = false;
    let statusCode = 200;
    const req = {
      ip: '197.156.80.12', // Shared carrier NAT IP
      socket: { remoteAddress: '197.156.80.12' },
      header: (name: string) => headers[name.toLowerCase()],
      body: {},
    } as unknown as Request;
    const res = {
      setHeader: () => undefined,
      status: (code: number) => {
        statusCode = code;
        return res;
      },
      json: () => res,
    } as unknown as Response;
    sharedIpLimiter(req, res, () => {
      nextCalled = true;
    });
    return { nextCalled, statusCode };
  };

  // Owner A exhausts their quota via x-api-key
  assert.equal(callWebhook({ 'x-api-key': 'spv_owner_aaaaaa' }).nextCalled, true);
  assert.equal(callWebhook({ 'x-api-key': 'spv_owner_aaaaaa' }).nextCalled, true);
  assert.equal(callWebhook({ 'x-api-key': 'spv_owner_aaaaaa' }).statusCode, 429);

  // Owner B on the exact same IP is unaffected via x-api-key
  assert.equal(callWebhook({ 'x-api-key': 'spv_owner_bbbbbb' }).nextCalled, true);

  // Owner C on the exact same IP using Authorization: Bearer is also unaffected
  assert.equal(callWebhook({ authorization: 'Bearer spv_owner_cccccc' }).nextCalled, true);

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'shoppay-multiowner-test-'));
  const originalCwd = process.cwd();
  try {
    process.chdir(tmpDir);
    const storeUrl = new URL('../server/store.ts', import.meta.url).href;
    const store = (await import(`${storeUrl}?case=multi`)) as typeof import('../server/store.ts');
    const createdKeys = new Set<string>();
    const ownerIds = ['usr_shop_a', 'usr_shop_b', 'usr_shop_c'];

    for (const userId of ownerIds) {
      store.updateDb((db) => {
        const settings = store.createDefaultOwnerSettings();
        assert.equal(settings.ignoreDebitsAndOtps, true);
        settings.webhookApiKey = store.createUniqueApiKey(db);
        createdKeys.add(settings.webhookApiKey);
        db.owners.push({
          userId,
          emailHash: `hash_${userId}`,
          passwordHash: 'pw',
          encryptedProfile: 'enc',
          createdAt: new Date().toISOString(),
          updatedAt: new Date().toISOString(),
          settings,
          encryptedSalespeople: [],
          transactions: [],
        });
      });
    }

    assert.equal(createdKeys.size, 3);
    const keys = Array.from(createdKeys);
    assert.equal(store.findOwnerByWebhookKey(store.getDb(), keys[0])?.userId, 'usr_shop_a');
    assert.equal(store.findOwnerByWebhookKey(store.getDb(), keys[1])?.userId, 'usr_shop_b');
    assert.equal(store.findOwnerByWebhookKey(store.getDb(), keys[2])?.userId, 'usr_shop_c');

    // Same clientMessageId stored in parallel for separate owners stays isolated
    store.updateDb((db) => {
      const a = store.findOwnerById(db, 'usr_shop_a')!;
      const b = store.findOwnerById(db, 'usr_shop_b')!;
      a.transactions.push({
        id: 'tx_a',
        clientMessageId: 'fwd_same_id',
        bankSenderId: 'CBE',
        bankName: 'CBE',
        amount: 100,
        amountFormatted: 'ETB 100.00',
        customerSender: 'Alice',
        referenceId: 'REF1',
        rawMessage: 'a',
        sanitizedMessage: 'a',
        balanceMasked: true,
        status: 'Sent',
        statusReason: 'ok',
        assignedSalespersonId: null,
        assignedSalespersonName: null,
        assignedTelegramChatId: null,
        source: 'Webhook',
        timestamp: new Date().toISOString(),
        createdAt: new Date().toISOString(),
      });
      b.transactions.push({
        id: 'tx_b',
        clientMessageId: 'fwd_same_id',
        bankSenderId: 'Telebirr',
        bankName: 'Telebirr',
        amount: 250,
        amountFormatted: 'ETB 250.00',
        customerSender: 'Bob',
        referenceId: 'REF2',
        rawMessage: 'b',
        sanitizedMessage: 'b',
        balanceMasked: true,
        status: 'Sent',
        statusReason: 'ok',
        assignedSalespersonId: null,
        assignedSalespersonName: null,
        assignedTelegramChatId: null,
        source: 'Webhook',
        timestamp: new Date().toISOString(),
        createdAt: new Date().toISOString(),
      });
    });

    const dbAfter = store.getDb();
    assert.equal(store.findOwnerById(dbAfter, 'usr_shop_a')!.transactions.length, 1);
    assert.equal(store.findOwnerById(dbAfter, 'usr_shop_b')!.transactions.length, 1);
    assert.equal(store.findOwnerById(dbAfter, 'usr_shop_c')!.transactions.length, 0);
    assert.equal(store.computeSummary(store.findOwnerById(dbAfter, 'usr_shop_a')!).totalVerifiedToday, 100);
    assert.equal(store.computeSummary(store.findOwnerById(dbAfter, 'usr_shop_b')!).totalVerifiedToday, 250);
  } finally {
    process.chdir(originalCwd);
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

// 5. Production encryption configuration must fail closed when absent or weak.
{
  const oldNodeEnv = process.env.NODE_ENV;
  const oldEncryptionKey = process.env.APP_ENCRYPTION_KEY;
  const oldSessionSecret = process.env.SESSION_SECRET;
  try {
    process.env.NODE_ENV = 'production';
    delete process.env.APP_ENCRYPTION_KEY;
    delete process.env.SESSION_SECRET;
    assert.throws(() => validateProductionSecrets(), /APP_ENCRYPTION_KEY.*32 characters/i);
    process.env.APP_ENCRYPTION_KEY = 'short-key';
    assert.throws(() => validateProductionSecrets(), /APP_ENCRYPTION_KEY.*32 characters/i);
    process.env.APP_ENCRYPTION_KEY = 'a'.repeat(48);
    process.env.SESSION_SECRET = 'short-session-secret';
    assert.throws(() => validateProductionSecrets(), /SESSION_SECRET.*32 characters/i);
    process.env.SESSION_SECRET = 's'.repeat(48);
    assert.doesNotThrow(() => validateProductionSecrets());

    const liveToken = issueSessionToken('usr_session_test');
    assert.equal(verifySessionToken(liveToken), 'usr_session_test');
    assert.equal(verifySessionToken(`${liveToken}tampered`), null);

    const sessionKey = crypto.createHmac('sha256', 'shoppay-session-v1')
      .update(process.env.SESSION_SECRET, 'utf8').digest();
    const expiredPayload = Buffer.from(JSON.stringify({
      uid: 'usr_expired',
      iat: Date.now() - 40 * 24 * 60 * 60 * 1000,
      exp: Date.now() - 10 * 24 * 60 * 60 * 1000,
      nonce: 'expired-test',
    }), 'utf8').toString('base64url');
    const expiredSignature = crypto.createHmac('sha256', sessionKey)
      .update(expiredPayload, 'utf8').digest('base64url');
    assert.equal(verifySessionToken(`${expiredPayload}.${expiredSignature}`), null);
  } finally {
    if (oldNodeEnv === undefined) delete process.env.NODE_ENV; else process.env.NODE_ENV = oldNodeEnv;
    if (oldEncryptionKey === undefined) delete process.env.APP_ENCRYPTION_KEY; else process.env.APP_ENCRYPTION_KEY = oldEncryptionKey;
    if (oldSessionSecret === undefined) delete process.env.SESSION_SECRET; else process.env.SESSION_SECRET = oldSessionSecret;
  }
}

console.log('ALL_RELIABILITY_TESTS_OK');
