package eu.xfsc.fc.core.service.dcp;

/*-
 * ---license-start
 * fc-service-core
 * ---
 * Copyright (c) 2022 - 2026 Contributors to the Eclipse Foundation
 * ---
 * See the NOTICE file(s) distributed with this work for additional
 * information regarding copyright ownership.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Apache License, Version 2.0 which is available at
 * https://www.apache.org/licenses/LICENSE-2.0.
 *
 * SPDX-License-Identifier: Apache-2.0
 * ---license-end
 */

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.OctetKeyPair;
import com.nimbusds.jose.jwk.gen.OctetKeyPairGenerator;
import eu.xfsc.fc.core.service.resolve.DidDocumentResolver;
import eu.xfsc.fc.core.service.verification.signature.JwtSignatureVerifier;
import foundation.identity.did.DIDDocument;
import foundation.identity.did.VerificationMethod;
import java.net.URI;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DcpEnvelopedPresentationVerifierTest {
  private static final String HOLDER = "did:web:holder";
  private static final String ISSUER = "did:web:issuer";
  private static final String AUD = "did:web:catalogue";
  private static final String CONTEXT = "https://www.w3.org/ns/credentials/v2";
  private final ObjectMapper mapper = new ObjectMapper();
  private final DidDocumentResolver resolver = mock(DidDocumentResolver.class);
  private final DcpEnvelopedPresentationVerifier verifier =
      new DcpEnvelopedPresentationVerifier(new JwtSignatureVerifier(resolver));
  private OctetKeyPair holderKey;
  private OctetKeyPair issuerKey;

  @BeforeEach
  void setup() throws Exception {
    holderKey = new OctetKeyPairGenerator(Curve.Ed25519).generate();
    issuerKey = new OctetKeyPairGenerator(Curve.Ed25519).generate();
    did(HOLDER, holderKey);
    did(ISSUER, issuerKey);
  }

  private void did(String did, OctetKeyPair key) {
    var method = mock(VerificationMethod.class);
    when(method.getId()).thenReturn(URI.create(did + "#key"));
    when(method.getPublicKeyJwk()).thenReturn(key.toPublicJWK().toJSONObject());
    var document = mock(DIDDocument.class);
    when(document.getAssertionMethodVerificationMethodsDereferenced()).thenReturn(List.of(method));
    when(resolver.resolveDidDocument(did)).thenReturn(document);
  }

  @Test
  void verifiesAllThreeOriginalSignaturesWithoutLegacyIssuerClaim() throws Exception {
    var identity = verifier.verify(envelope(HOLDER, ISSUER, Instant.now().plusSeconds(120), false), HOLDER, ISSUER, AUD);
    assertEquals(HOLDER, identity.participantDid());
    verify(resolver, times(2)).resolveDidDocument(HOLDER);
    verify(resolver).resolveDidDocument(ISSUER);
  }

  @Test
  void queryConstraintsUseDecodedViewButAuthenticationKeepsSignedBytes() throws Exception {
    var original = envelope(HOLDER, ISSUER, Instant.now().plusSeconds(120), false);
    var response = new de.eecc.dcp.message.PresentationResponseMessage(
        List.of("https://w3id.org/dspace-dcp/v1.0/dcp.jsonld"), "PresentationResponseMessage", List.of(original), null);
    var view = DcpEnvelopedPresentationVerifier.queryView(response);
    de.eecc.dcp.query.template.constructx.MembershipQueryDefinition.INSTANCE
        .requiresIssuer(ISSUER).requiresSubjectId(HOLDER).assertResponseMatches(view);
    assertEquals(original, response.presentation().getFirst());
    var properties = new eu.xfsc.fc.core.config.DcpProperties();
    properties.setAudience(AUD);
    properties.getPostAssets().setRequiredIssuer(ISSUER);
    var transport = mock(DcpVerifierService.class);
    when(transport.pullForAuthentication("Bearer si", DcpPurposes.POST_ASSETS))
        .thenReturn(new DcpVerifierService.PulledPresentation(HOLDER, response));
    var legacy = mock(eu.xfsc.fc.core.service.verification.VerificationService.class);
    var authentication = new DcpMachineAuthenticationService(transport, legacy, properties, verifier);
    assertEquals(HOLDER, authentication.authenticateMachineAccess("Bearer si").participantDid());
    verifyNoInteractions(legacy);
  }

  @Test
  void rejectsWrongSubjectAndIssuer() throws Exception {
    var otherSubject = envelope("did:web:other", ISSUER, Instant.now().plusSeconds(120), false);
    assertThrows(RuntimeException.class, () -> verifier.verify(otherSubject, HOLDER, ISSUER, AUD));
    var otherIssuer = envelope(HOLDER, "did:web:other", Instant.now().plusSeconds(120), false);
    assertThrows(RuntimeException.class, () -> verifier.verify(otherIssuer, HOLDER, ISSUER, AUD));
  }

  @Test
  void rejectsExpiredMembership() throws Exception {
    var token = envelope(HOLDER, ISSUER, Instant.now().minusSeconds(2), false);
    assertThrows(RuntimeException.class, () -> verifier.verify(token, HOLDER, ISSUER, AUD));
  }

  @Test
  void rejectsForgedCredentialEvenWithValidHolderSignatures() throws Exception {
    var token = envelope(HOLDER, ISSUER, Instant.now().plusSeconds(120), true);
    assertThrows(RuntimeException.class, () -> verifier.verify(token, HOLDER, ISSUER, AUD));
  }

  @Test
  void rejectsTamperedOuterEnvelope() throws Exception {
    var token = envelope(HOLDER, ISSUER, Instant.now().plusSeconds(120), false).asText().split("\\.");
    token[2] = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[64]);
    assertThrows(RuntimeException.class, () -> verifier.verify(new TextNode(String.join(".", token)), HOLDER, ISSUER, AUD));
  }

  @Test
  void rejectsMissingAssertionRelationship() throws Exception {
    var token = envelope(HOLDER, ISSUER, Instant.now().plusSeconds(120), false);
    when(resolver.resolveDidDocument(ISSUER).getAssertionMethodVerificationMethodsDereferenced()).thenReturn(List.of());
    assertThrows(RuntimeException.class, () -> verifier.verify(token, HOLDER, ISSUER, AUD));
  }

  @Test
  void rejectsHolderAudienceAndTimeMismatchesInSignedInnerPresentation() throws Exception {
    for (var field : List.of("holder", "aud", "iss", "exp", "nbf")) {
      var token = alteredVp(vp -> {
        if (field.equals("exp")) {
          vp.put(field, Instant.now().minusSeconds(10).getEpochSecond());
        } else if (field.equals("nbf")) {
          vp.put(field, Instant.now().plusSeconds(300).getEpochSecond());
        } else {
          vp.put(field, "did:web:wrong");
        }
      });
      assertThrows(RuntimeException.class, () -> verifier.verify(token, HOLDER, ISSUER, AUD), field);
    }
  }

  @Test
  void rejectsAmbiguousCredentialsAndWrongContext() throws Exception {
    var multiple = alteredVp(vp -> {
      var credentials = (com.fasterxml.jackson.databind.node.ArrayNode) vp.get("verifiableCredential");
      credentials.add(credentials.get(0).deepCopy());
    });
    assertThrows(RuntimeException.class, () -> verifier.verify(multiple, HOLDER, ISSUER, AUD));
    var wrongContext = alteredVp(vp -> vp.put("@context", "https://attacker.example/context"));
    assertThrows(RuntimeException.class, () -> verifier.verify(wrongContext, HOLDER, ISSUER, AUD));
  }

  private JsonNode alteredVp(java.util.function.Consumer<com.fasterxml.jackson.databind.node.ObjectNode> change)
      throws Exception {
    var outer = (com.fasterxml.jackson.databind.node.ObjectNode) de.eecc.dcp.vp.PresentationParser.parseJwtPayload(
        envelope(HOLDER, ISSUER, Instant.now().plusSeconds(120), false).asText());
    var vp = (com.fasterxml.jackson.databind.node.ObjectNode) de.eecc.dcp.vp.PresentationParser.parseJwtPayload(
        outer.get("id").asText().substring("data:application/vp+jwt,".length()));
    change.accept(vp);
    outer.put("id", "data:application/vp+jwt," + sign(mapper.convertValue(vp, Map.class), holderKey, HOLDER));
    return new TextNode(sign(mapper.convertValue(outer, Map.class), holderKey, HOLDER));
  }

  private JsonNode envelope(String subject, String issuer, Instant until, boolean forge) throws Exception {
    String vc = sign(Map.of("@context", List.of(CONTEXT), "type", List.of("VerifiableCredential", "MembershipCredential"),
        "issuer", issuer, "credentialSubject", List.of(Map.of("id", subject, "isMember", true)),
        "validFrom", Instant.now().minusSeconds(60).toString(), "validUntil", until.toString()),
        forge ? holderKey : issuerKey, ISSUER);
    String vp = sign(Map.of("@context", List.of(CONTEXT), "type", "VerifiablePresentation", "holder", HOLDER,
        "verifiableCredential", List.of(Map.of("@context", CONTEXT, "type", "EnvelopedVerifiableCredential",
            "id", "data:application/vc+jwt," + vc))), holderKey, HOLDER);
    return new TextNode(sign(Map.of("@context", List.of(CONTEXT), "type", "EnvelopedVerifiablePresentation",
        "id", "data:application/vp+jwt," + vp), holderKey, HOLDER));
  }

  private String sign(Map<String, Object> claims, OctetKeyPair key, String signer) throws Exception {
    var encoder = Base64.getUrlEncoder().withoutPadding();
    String input = encoder.encodeToString(mapper.writeValueAsBytes(Map.of("alg", "Ed25519", "kid", signer + "#key")))
        + "." + encoder.encodeToString(mapper.writeValueAsBytes(claims));
    byte[] prefix = HexFormat.of().parseHex("302e020100300506032b657004220420");
    byte[] encoded = java.util.Arrays.copyOf(prefix, prefix.length + 32);
    System.arraycopy(key.getD().decode(), 0, encoded, prefix.length, 32);
    var signature = Signature.getInstance("Ed25519");
    signature.initSign(KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(encoded)));
    signature.update(input.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    return input + "." + encoder.encodeToString(signature.sign());
  }
}
