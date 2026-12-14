# Formal backend wiring (2026-12-09)

The app now talks only to the formal backend. No BWH password session,
no human-challenge question, no registration entry.

## Login

- Authority: Cognito pool `flylink-cognito-portal-prod`
  (`ap-northeast-1_k52Oj4Qhc`, Tokyo `ap-northeast-1`).
- Hash-imported users: bootstrap client
  `flylink-portal-prod-first-login-bootstrap` USER_PASSWORD_AUTH first
  login, tokens discarded; then SRP on main client
  `flylink-portal-prod-web` in the same interaction (web-portal parity).
- SOFTWARE_TOKEN_MFA challenge is answered in-app (TOTP form).
- The repository session reference is the Cognito refresh token
  (1-day validity, persisted in the existing encrypted session store);
  5-minute access tokens live only in the transport and are renewed
  from the refresh token. Login confirms the bound account via
  `GET /api/read/v1/me` before admitting the session.

## API

All business calls go to `portal.gccwebos.com` formal routes with
`Authorization: Bearer <access token>`:

- Reads: `/api/read/v1/me`, `me/wallet`, `me/wallet/ledger`,
  `catalog/offers`, `recharge/offers`, `me/commerce/orders`,
  `me/recharge/orders`, `me/deferred/transitions`,
  `me/referral/profile`, `me/referral/performance`, `me/entitlements`.
- Money writes: `/api/write/v1/me/checkout/quote|confirm|cancel`,
  `me/recharge/orders`, `me/referral/link` (Idempotency-Key required).
- Wallet / recharge-offers / ledger / referral-profile projections are
  adapted losslessly to the app's internal contracts, mirroring the
  production web client.

## Fail-closed degradations (no BWH fallback)

- Credential delivery (`resources/current/setup` + ack) and security
  state have no formal equivalent yet: local 503, no network call.
  Resource overview reads formal entitlements; an existing entitlement
  is shown as reconciliation-required, never as a deliverable resource.
- Commerce model is config-derived: local `legacy` degradation.
- Registration is closed: no UI entry, production gateway fails closed
  with no network call.

Internal repository contracts still name legacy `/api/portal/*` shapes;
translation happens only in `FormalBackend` + `HttpsPortalTransport`,
so no legacy path reaches the wire.
