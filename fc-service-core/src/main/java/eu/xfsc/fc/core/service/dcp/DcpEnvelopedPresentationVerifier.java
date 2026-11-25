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
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nimbusds.jwt.SignedJWT;
import de.eecc.dcp.message.PresentationResponseMessage;
import de.eecc.dcp.vp.PresentationParser;
import eu.xfsc.fc.core.security.DcpIdentity;
import eu.xfsc.fc.core.service.verification.signature.JwtSignatureVerifier;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Bounded VC 2.0 DCP envelope verification; original signed bytes are never rewritten. */
@Component
@RequiredArgsConstructor
public class DcpEnvelopedPresentationVerifier {
  private static final String CONTEXT = "https://www.w3.org/ns/credentials/v2";
  private static final String VP_URI = "data:application/vp+jwt,";
  private static final String VC_URI = "data:application/vc+jwt,";
  private final JwtSignatureVerifier signatures;

  static boolean supports(JsonNode presentation) {
    return presentation != null && presentation.isTextual()
        && hasType(payload(presentation.asText()), "EnvelopedVerifiablePresentation");
  }

  /** Decoded view only for EECC query constraints. Authentication still uses the original response. */
  static PresentationResponseMessage queryView(PresentationResponseMessage response) {
    if (response.presentation() == null) {
      return response;
    }
    var views = response.presentation().stream().map(p -> {
      if (!supports(p)) {
        return p;
      }
      var decoded = decode(p.asText());
      ObjectNode vp = decoded.vp().deepCopy();
      ObjectNode vc = decoded.vc().deepCopy();
      // EECC 1.0.0 expects an object here; VC 2.0 also permits a singleton array.
      JsonNode subjects = vc.get("credentialSubject");
      if (subjects != null && subjects.isArray() && subjects.size() == 1) {
        vc.set("credentialSubject", subjects.get(0));
      }
      vp.putArray("verifiableCredential").add(vc);
      return (JsonNode) vp;
    }).toList();
    return new PresentationResponseMessage(response.context(), response.type(), views, response.presentationSubmission());
  }

  public DcpIdentity verify(JsonNode presentation, String holder, String issuer, String audience) {
    var decoded = decode(presentation.asText());
    // Trust comes from the validated SI token and configured issuer, not unverified kid/claims.
    verifyToken(presentation.asText(), holder, audience);
    verifyToken(decoded.vpJwt(), holder, audience);
    verifyToken(decoded.vcJwt(), issuer, null);
    require(holder.equals(decoded.vp().path("holder").asText()), "VP holder mismatch");
    JsonNode vc = decoded.vc();
    JsonNode issuerNode = vc.get("issuer");
    require(issuerNode != null && issuer.equals(issuerNode.isTextual()
        ? issuerNode.asText() : issuerNode.path("id").asText()), "Membership issuer mismatch");
    require(hasType(vc, "MembershipCredential"), "Membership type missing");
    JsonNode subjects = vc.get("credentialSubject");
    if (subjects != null && subjects.isArray()) {
      require(subjects.size() == 1, "Ambiguous membership subjects");
      subjects = subjects.get(0);
    }
    require(subjects != null && subjects.isObject()
        && holder.equals(subjects.path("id").asText()), "Membership subject mismatch");
    require(vc.path("validFrom").isTextual() && vc.path("validUntil").isTextual(),
        "Membership validity bounds required");
    try {
      DcpProofValidity.check(SignedJWT.parse(decoded.vcJwt()).getJWTClaimsSet(), vc, Instant.now());
    } catch (java.text.ParseException ex) {
      throw new IllegalArgumentException("Malformed membership JWT");
    }
    return new DcpIdentity(holder, holder);
  }

  private void verifyToken(String token, String signer, String audience) {
    signatures.verify(token, signer);
    try {
      var claims = SignedJWT.parse(token).getJWTClaimsSet();
      DcpProofValidity.check(claims, null, Instant.now());
      if (audience != null && claims.getAudience() != null && !claims.getAudience().isEmpty()) {
        require(claims.getAudience().contains(audience), "Presentation audience mismatch");
      }
    } catch (java.text.ParseException ex) {
      throw new IllegalArgumentException("Malformed proof JWT");
    }
  }

  private static Decoded decode(String token) {
    JsonNode outer = payload(token);
    requireContext(outer);
    require(hasType(outer, "EnvelopedVerifiablePresentation"), "Expected VP envelope");
    String vpJwt = dataJwt(outer, VP_URI);
    JsonNode vp = payload(vpJwt);
    requireContext(vp);
    require(hasType(vp, "VerifiablePresentation"), "Expected VC 2.0 presentation");
    JsonNode credentials = vp.get("verifiableCredential");
    require(credentials != null && credentials.isArray() && credentials.size() == 1,
        "Exactly one membership credential required");
    JsonNode envelope = credentials.get(0);
    requireContext(envelope);
    require(hasType(envelope, "EnvelopedVerifiableCredential"), "Expected VC envelope");
    String vcJwt = dataJwt(envelope, VC_URI);
    JsonNode vc = payload(vcJwt);
    requireContext(vc);
    require(hasType(vc, "VerifiableCredential"), "Expected VC 2.0 credential");
    require(!vc.has("vc") && !vc.has("vp"), "Ambiguous credential payload");
    return new Decoded(vpJwt, vcJwt, vp, vc);
  }

  private static JsonNode payload(String token) {
    JsonNode node = PresentationParser.parseJwtPayload(token);
    require(node != null && node.isObject(), "Invalid JWT payload");
    return node;
  }

  private static String dataJwt(JsonNode envelope, String prefix) {
    JsonNode id = envelope.get("id");
    require(id != null && id.isTextual() && id.asText().startsWith(prefix), "Invalid data JWT envelope");
    String token = id.asText().substring(prefix.length());
    require(PresentationParser.isCompactJwt(token), "Expected signed compact JWT");
    return token;
  }

  private static void requireContext(JsonNode node) {
    require(contains(node.get("@context"), CONTEXT), "Expected VC 2.0 context");
  }

  private static boolean hasType(JsonNode node, String type) {
    return contains(node.get("type"), type);
  }

  private static boolean contains(JsonNode node, String value) {
    if (node == null) {
      return false;
    }
    if (node.isTextual()) {
      return value.equals(node.asText());
    }
    if (node.isArray()) {
      for (JsonNode item : node) {
        if (item.isTextual() && value.equals(item.asText())) {
          return true;
        }
      }
    }
    return false;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }

  private record Decoded(String vpJwt, String vcJwt, JsonNode vp, JsonNode vc) { }
}
