# Google OIDC desktop adapter

Add `net.wti.core:xapi-auth-google` only in applications that want Google
sign-in. The optional provider uses the [Nimbus OAuth/OpenID Connect SDK](https://connect2id.com/products/nimbus-oauth-openid-connect-sdk)
for PKCE, OAuth messages and ID token validation. The core auth artifact
does not depend on Nimbus or this module.

The adapter requests `openid profile` because Google requires OpenID plus
profile or email. It does not retain profile claims or use email as identity.
It uses Google's verified canonical issuer and subject as the identity, not as
an app membership or resource authorization. There are no resource scopes,
native account linking, persisted access/refresh credentials, or public
configuration. The Google-specific `access_type=offline` request option is
opt-in; Google may still omit a refresh token.

## Later manual smoke test

1. In a separate approved development project in [Google Auth Platform](https://support.google.com/cloud/answer/15544987),
   configure consent branding and audience for the test account. If using an
   External Testing audience, add the chosen account as a test user as
   applicable. Create an OAuth client of type **Desktop app**, not Web
   application, and provide its client ID and, if supplied by Google, desktop
   client secret through local application configuration. A desktop client
   is public and the client secret is not a substitute for PKCE.
2. In the host app, bind an HTTP listener only to `127.0.0.1` on a free port,
   for example `http://127.0.0.1:<bound-port>/callback`. A desktop loopback
   redirect uses the actual local port, not a Web client redirect allowlist.
   Pass that URI to `begin`; open the resulting URL in the system browser.
   Forward the exact callback URI and login object to `complete` off the UI
   thread. Close the listener after completion, cancellation, or timeout;
   do not log either URL. This module does not start the listener or browser.
   See [Google’s installed-app flow](https://developers.google.com/identity/protocols/oauth2/native-app)
   and [Google’s OIDC reference](https://developers.google.com/identity/openid-connect/reference).
3. Verify Connected and the intended account without recording identity or
   tokens. Separately opt into offline access and check refresh only if Google
   issues a refresh token; omission is a normal reconnect path. Verify local
   disconnect. Do not request YouTube scopes or otherwise connect a service.

Run from `net.wti.core/`: `./gradlew :xapi-auth:test :xapi-auth-google:test`.
The Google test suite uses fixture transport and locally generated test-only
signing keys. It does not open a browser or call Google.
