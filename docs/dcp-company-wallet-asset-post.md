# Company wallet asset publish

The company wallet signs the asset and calls the catalogue. The catalogue then pulls the membership credential back from that same wallet before it stores anything. Machine authentication itself is described in [DCP machine authentication](dcp-asset-authentication.md).

`POST /assets` carries two separate things. The bearer token proves who is calling. The body is the asset credential. A `PresentationResponseMessage` is rejected.

```mermaid
sequenceDiagram
    autonumber
    participant Issuer as Membership issuer
    participant Wallet as Company wallet
    participant DID as Company DID document
    participant FC as Federated catalogue

    Note over Issuer, Wallet: Before the first publish
    Issuer->>Wallet: MembershipCredential for the company DID
    Note over Wallet: Store the compact JWT<br/>Allow the catalogue verifier to query it<br/>Advertise CredentialService on the DID

    Note over Wallet, FC: Publish one asset
    Wallet->>Wallet: Sign the asset VC, issuer = company DID
    Wallet->>Wallet: Mint client SI token, audience = catalogue
    Wallet->>FC: POST /assets, Bearer client SI token, body = asset VC

    Note over FC: Validate SI token and consume jti
    FC->>DID: Resolve company DID
    DID-->>FC: CredentialService URL
    FC->>FC: Mint verifier SI token, audience = company DID
    FC->>Wallet: POST /presentations/query, MembershipCredential scope
    Wallet-->>FC: One VP-JWT with one MembershipCredential JWT

    Note over FC: Both signatures verify<br/>Subject = company DID = asset issuer
    FC-->>Wallet: 201 Created
```

Two credentials and two tokens stay separate.

| Piece | Who signs it | What it is |
|---|---|---|
| Membership credential | Membership issuer | Proof the company belongs. Stored in the wallet. Never sent as the asset. |
| Asset credential | Company wallet, `assertionMethod` | The `POST /assets` body. Issuer is the company DID. |
| Client SI token | Company wallet, `capabilityInvocation` | `Authorization` on `POST /assets`. Audience is the catalogue. |
| Verifier SI token | Catalogue | `Authorization` on the presentation query. Audience is the company DID; the discovered CredentialService URL is the HTTP destination. |

## Where each value is set

The same identifier has to appear on both sides. The wallet does not have a catalogue client yet, so the two catalogue values in the wallet column are settings that client must receive.

| Value | Company wallet | Federated catalogue |
|---|---|---|
| DCP switched on | `wallet.protocol.dcp.enabled=true` | Already required for machine calls |
| Public wallet host | `wallet.protocol.dcp.base-domain` | Must be able to resolve the company `did:web` and call `https://{base-domain}/api/dcp/cs/{did}/presentations/query` |
| Company DID | Holder of the DCP key and subject of the membership credential | SI `sub`, membership subject, and asset issuer must all be this DID |
| Catalogue audience | Audience of the client SI token | `FEDERATED_CATALOGUE_DCP_AUDIENCE`, exact string match |
| Catalogue verifier DID | Presentation access rule: allow this DID to request `MembershipCredential` | `FEDERATED_CATALOGUE_DCP_VERIFIER_DID` |
| Catalogue signing key | Nothing. The wallet only checks the verifier token | `FEDERATED_CATALOGUE_DCP_VERIFIER_SIGNING_KEY`, a `capabilityInvocation` key on the verifier DID |
| Membership issuer DID | Issuer of the stored `MembershipCredential` | `FEDERATED_CATALOGUE_DCP_POST_ASSETS_REQUIRED_ISSUER` |
| Membership query | Answer `org.eclipse.dspace.dcp.vc.type:MembershipCredential:read` with one VP-JWT | Stored `POST_ASSETS` query for that scope |
| DCP key | Ed25519, shared with controller `dcp`, purposes `authentication` and `capabilityInvocation` | Resolved from the company DID document |
| Asset signing key | `assertionMethod` on the company DID | Used when the catalogue verifies the uploaded credential |

An empty wallet access list denies the pull. The DID document only advertises `CredentialService` while DCP is enabled and the catalogue resolves the document from the wallet.

The catalogue accepts exactly one VP-JWT containing exactly one signed `MembershipCredential` JWT (compact JWT or enveloped `vc+jwt`). Both signatures must verify. The membership subject, the SI subject, and the asset issuer must be the same company DID. Send the asset as `application/vc+jwt` or `application/vc+ld+json`.

## Construct-X EDC wallet integration

The wallet configuration names above describe the company-wallet adapter; they are
not configuration keys for the EDC-based Construct-X wallet. For Construct-X, obtain
the client SI token from its STS using the catalogue audience and a
`bearer_access_scope` matching the membership read scope. Forward the complete SI
token to the catalogue, not just its nested presentation access token.

Generated MEMBERSHIP and required-credential-type queries include `:read`.
Explicit custom SCOPE definitions remain unchanged and must be configured to match
the wallet grant. Existing database migrations are not rewritten.

The catalogue accepts a VP 1.0 JWT wrapper as well as VP 2.0 wrappers, but contained
credentials still undergo VC 2.0 semantic validation. Original VP/VC signatures,
trusted issuer, holder binding, validity and SI replay checks remain mandatory.
The holder's signing keys need `capabilityInvocation` for SI tokens and
`assertionMethod` for presentations; the membership issuer's key also needs
`assertionMethod`. A wallet patch adding only `authentication` and
`capabilityInvocation` does not establish complete presentation interoperability.

The separately authorized admin upload route on dev is retained. It is not used
as a substitute for the DCP-authenticated machine flow through `POST /assets`.
