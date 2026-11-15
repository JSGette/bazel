// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class RunfilesAdmissionProfileTest {
  @Test
  public void tinyPreservesExistingAdmissionAndAccounting() {
    var tiny = RunfilesAdmissionProfile.TINY_V1;
    assertThat(tiny.shape().files()).isEqualTo(16);
    assertThat(tiny.shape().partitions()).isEqualTo(64);
    assertThat(tiny.shape().edges()).isEqualTo(256);
    assertThat(tiny.maximumLivePartitions()).isEqualTo(256);
    assertThat(tiny.maximumPages()).isEqualTo(16);
    assertThat(tiny.codecEntries()).isEqualTo(4096);
    assertThat(tiny.mappingWorkBytes()).isEqualTo(32L << 20);
    assertThat(tiny.codecWorkBytes()).isEqualTo(64L << 20);
    assertThat(tiny.rebuildWorkBytes()).isEqualTo(40L << 20);
    assertThat(tiny.operationBytes(4 << 20)).isEqualTo(116L << 20);
    assertThat(tiny.retainedBytes()).isEqualTo(2L << 20);
    assertThat(tiny.minimumRootBytes()).isEqualTo(192L << 20);
    assertThat(tiny.pageCharge(8, 23, 1)).isEqualTo(1024 + 8 * 1024 + 256);
    assertThat(tiny.slotCharge(32)).isEqualTo(1024);
  }

  @Test
  public void wideReservesOneWholeOperationWithoutChangingRecordOrRetryLimits() {
    var wide = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    assertThat(wide.maximumRecordBytes()).isEqualTo(4 << 20);
    assertThat(wide.maximumAttempts()).isEqualTo(4);
    assertThat(wide.maximumReconstructionPasses()).isEqualTo(65);
    assertThat(wide.retainedBytes()).isEqualTo(192L << 20);
    assertThat(wide.rebuildWorkBytes()).isEqualTo(304L << 20);
    assertThat(wide.operationBytes(4 << 20)).isEqualTo(636L << 20);
    assertThat(wide.minimumRequiredRootBytes()).isEqualTo((840L << 20) + 16384);
    assertThat(wide.minimumRootBytes()).isEqualTo(1L << 30);
    assertThat(wide.minimumRequiredRootBytes()).isLessThan(wide.minimumRootBytes());
    // Modified UTF-8 is at most three bytes per native class character. BAOS growth is at
    // most twice the bounded body and its final copy adds at most one further body.
    assertThat(wide.maximumCertificateBytes()).isEqualTo(4096L + 786L * 4096 + 4L * 8192);
    assertThat(3 * wide.maximumCertificateBytes()).isAtMost(16L << 20);
  }

  @Test
  public void fewPartitionsWithManyAliasesAreChargedOnBothPageAndSurvivingSlot() {
    var wide = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    long page = wide.pageCharge(3, 8192, 0);
    long slot = wide.slotCharge(8192);
    assertThat(page).isEqualTo(1024 + 3 * 1024 + 32 * 8192);
    assertThat(slot).isEqualTo(1024 + 32 * 8192);
    assertThat(page).isGreaterThan(3 * 1024 + 1024);
    var oldFlatAllowance = new ByteBudget(3 * 1024 + 1024);
    assertThrows(IllegalArgumentException.class, () -> oldFlatAllowance.tryAcquire(page));
    assertThat(oldFlatAllowance.snapshot().usedBytes()).isEqualTo(0);
    // Retirement of the page does not remove the independent scalar vector retained by a slot.
    assertThat(wide.retainedCharge(0, 0, 1, 8192, 0, 0, 0, 0)).isEqualTo(4096 + slot);
  }

  @Test
  public void finiteCountCapsDoNotSilentlyPromiseCartesianMaximumFitsRetainedLedger() {
    var wide = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    long bytes =
        wide.retainedCharge(
            0,
            0,
            wide.maximumLivePartitions(),
            (long) wide.maximumLivePartitions() * wide.shape().edges(),
            0,
            0,
            0,
            0);
    assertThat(bytes).isGreaterThan(wide.retainedBytes());
    var retained = new ByteBudget(wide.retainedBytes());
    assertThrows(IllegalArgumentException.class, () -> retained.tryAcquire(bytes));
    assertThat(retained.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void profileSelectionAndCanonicalBindingAreExact() throws Exception {
    for (var profile : RunfilesAdmissionProfile.values()) {
      assertThat(RunfilesAdmissionProfile.fromId(profile.id())).isSameInstanceAs(profile);
      assertThat(profile.digest())
          .isEqualTo(
              HexFormat.of()
                  .formatHex(
                      MessageDigest.getInstance("SHA-256")
                          .digest(profile.canonical().getBytes(StandardCharsets.UTF_8))));
      assertThat(profile.canonical()).contains("\nedgeBytes=");
      assertThat(profile.canonical()).contains("\nserializationMemos=");
      assertThat(profile.canonical()).contains("\ncertificatePartitionBytes=786\n");
      String expectedDigest =
          switch (profile) {
            case TINY_V1 -> "572fa526c5ae4defc122abcae6fe8d9def5ea5675aca243be591b16929c0df22";
            case WIDE_CENSUS_V1 ->
                "2984500a9c698170d4c6260ef833852b2c931183316b6153d0a46b239c0c7f80";
          };
      assertThat(profile.digest()).isEqualTo(expectedDigest);
      // Immutable native test evidence lets a later preregistration cross-check its Python schema.
      System.out.println(
          "SKYWALKER_RUNFILES_ADMISSION_PROFILE " + profile.id() + " " + profile.digest());
    }
    assertThat(RunfilesAdmissionProfile.TINY_V1.digest())
        .isNotEqualTo(RunfilesAdmissionProfile.WIDE_CENSUS_V1.digest());
    assertThrows(IllegalArgumentException.class, () -> RunfilesAdmissionProfile.fromId("wide"));
    assertThrows(IllegalArgumentException.class, () -> RunfilesAdmissionProfile.fromId("tiny-v1 "));
  }

  @Test
  public void chargeArithmeticRejectsNegativeOversizedAndOverflowingDimensions() {
    var wide = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    assertThrows(IllegalArgumentException.class, () -> wide.pageCharge(1, 8193, 0));
    assertThrows(IllegalArgumentException.class, () -> wide.slotCharge(-1));
    assertThrows(IllegalArgumentException.class, () -> wide.pageCharge(1, 1, 2));
    assertThrows(IllegalArgumentException.class, () -> wide.operationBytes((4 << 20) + 1));
    assertThrows(
        ArithmeticException.class, () -> wide.retainedCharge(Long.MAX_VALUE, 0, 1, 0, 1, 0, 0, 0));
    assertThrows(
        ArithmeticException.class,
        () -> wide.retainedCharge(0, Long.MAX_VALUE, 1, Long.MAX_VALUE, 1, 0, 0, 0));
  }
}
