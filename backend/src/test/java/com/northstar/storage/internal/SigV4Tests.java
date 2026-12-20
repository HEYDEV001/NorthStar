package com.northstar.storage.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * AWS Signature Version 4 (step 4.5a), checked against AWS's own published examples: the SigV4 test suite's
 * {@code get-vanilla}, and the S3 documentation's GET and PUT object examples ("Signature Calculations for the
 * Authorization Header: Transferring Payload in a Single Chunk"). The example keys are AWS's documentation keys, not
 * real ones. The adapter was also checked by hand against local Supabase Storage's S3 endpoint (step 4.5a's handover).
 */
class SigV4Tests {

    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    @Test
    void theTestSuitesGetVanilla() {
        SigV4 signer = new SigV4("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", "us-east-1", "service");
        Instant at = Instant.parse("2015-08-30T12:36:00Z");

        String authorization = signer.authorization(
                "GET",
                "/",
                Map.of("Host", "example.amazonaws.com", "X-Amz-Date", "20150830T123600Z"),
                EMPTY_SHA256,
                at);

        assertThat(authorization)
                .isEqualTo("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request,"
                        + " SignedHeaders=host;x-amz-date,"
                        + " Signature=5fa00fa31553b73ebf1942676e86291e8372ff2a2260956d9b8aae1d763fbf31");
    }

    @Test
    void theS3DocumentationsGetObject() {
        SigV4 signer = new SigV4("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "us-east-1", "s3");
        Instant at = Instant.parse("2013-05-24T00:00:00Z");

        String authorization = signer.authorization(
                "GET",
                "/test.txt",
                Map.of(
                        "host", "examplebucket.s3.amazonaws.com",
                        "range", "bytes=0-9",
                        "x-amz-content-sha256", EMPTY_SHA256,
                        "x-amz-date", "20130524T000000Z"),
                EMPTY_SHA256,
                at);

        assertThat(authorization)
                .isEqualTo("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request,"
                        + " SignedHeaders=host;range;x-amz-content-sha256;x-amz-date,"
                        + " Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41");
    }

    @Test
    void theS3DocumentationsPutObjectWithAPathThatNeedsEncoding() {
        SigV4 signer = new SigV4("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "us-east-1", "s3");
        Instant at = Instant.parse("2013-05-24T00:00:00Z");
        String payloadHash = SigV4.sha256Hex("Welcome to Amazon S3.".getBytes(StandardCharsets.UTF_8));
        assertThat(payloadHash).isEqualTo("44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072");

        String authorization = signer.authorization(
                "PUT",
                "/test$file.text",
                Map.of(
                        "date", "Fri, 24 May 2013 00:00:00 GMT",
                        "host", "examplebucket.s3.amazonaws.com",
                        "x-amz-content-sha256", payloadHash,
                        "x-amz-date", "20130524T000000Z",
                        "x-amz-storage-class", "REDUCED_REDUNDANCY"),
                payloadHash,
                at);

        assertThat(authorization)
                .isEqualTo("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request,"
                        + " SignedHeaders=date;host;x-amz-content-sha256;x-amz-date;x-amz-storage-class,"
                        + " Signature=98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd");
    }

    @Test
    void eachPathSegmentIsEncodedOnceAndSlashesAreKept() {
        assertThat(SigV4.canonicalUri("/test$file.text")).isEqualTo("/test%24file.text");
        assertThat(SigV4.canonicalUri("/storage/v1/s3/media/a-b_c.d~e/f.ogg"))
                .isEqualTo("/storage/v1/s3/media/a-b_c.d~e/f.ogg");
        assertThat(SigV4.canonicalUri("/a b/ü")).isEqualTo("/a%20b/%C3%BC");
        assertThat(SigV4.canonicalUri("")).isEqualTo("/");
    }

    @Test
    void theHostAndTheSigningTimeAreAlwaysSigned() {
        SigV4 signer = new SigV4("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", "us-east-1", "s3");
        Instant at = Instant.parse("2015-08-30T12:36:00Z");
        assertThatThrownBy(() ->
                        signer.authorization("GET", "/", Map.of("x-amz-date", "20150830T123600Z"), EMPTY_SHA256, at))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> signer.authorization(
                        "GET", "/", Map.of("host", "h", "x-amz-date", "20150830T123601Z"), EMPTY_SHA256, at))
                .as("x-amz-date at another time than the signing")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void itsToStringHoldsNoKey() {
        SigV4 signer = new SigV4("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", "ap-south-1", "s3");
        assertThat(signer.toString()).doesNotContain("AKIDEXAMPLE", "wJalr");
    }
}
