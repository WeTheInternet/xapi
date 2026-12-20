# External identity

This optional Java 8 library adds no runtime dependency and does not change XApi's
existing servlet authentication. Its focused test command, from `net.wti.core/`, is
`./gradlew :xapi-auth:test`.

- **`api`** exposes an identity identified by the exact verified issuer and subject,
  plus connection state. This is not a project membership, app authorization, email
  address, or consent to a resource API.
- **`spi`** is for trusted provider adapters, not consumer code. An adapter verifies
  identity and obtains grants using established libraries. Credentials stay in
  adapter-owned handles. No token serialization, storage, browser interaction, or
  protocol implementation is provided here.
- **`impl`** manages one in-memory grant slot. Reuse a coordinator for callers to
  the same grant. Refresh triggers when access is expired, is single-flight per
  slot, and never retries automatically. A caller may explicitly retry a temporary
  failure. Missing refresh authorization or a revoked grant requires reconnect.
  Disconnect invalidates pending results locally, not at the provider.

A Google adapter should be opt-in and exercise the existing seams before adding
shared API. Use an established Google Java OAuth client and OIDC verification.
For native apps, use platform-appropriate installed-app authorization in an
external browser. Ask for resource scopes separately from login. Keep optional
Google-specific request options in the adapter (or a namespaced, defensively
copied read-only extras map if another consumer needs it), never in identity
or credential objects. No live sign-in or access to resource APIs is part of
this slice.
