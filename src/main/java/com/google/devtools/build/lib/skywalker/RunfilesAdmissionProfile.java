// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Immutable, versioned admission domains for one runfiles authority. Counts are domain-specific:
 * survey objects, identity partitions, serialization memos and declared bytes are not
 * interchangeable. These declared structural reservations do not qualify transitive native or
 * whole-process heap. Individual maxima need not fit simultaneously: the shared retained ledger may
 * refuse admission.
 */
public enum RunfilesAdmissionProfile {
  TINY_V1(
      "tiny-v1",
      new Shape(16, 64, 256, 32, 32, 256, 16, 64, 32768, 258, 384, 20),
      4096,
      32L << 20,
      new SerializationLimits(200000, 100000, 128, 65536, 2000000, 64L << 20),
      256,
      16,
      2L << 20,
      8L << 20,
      0,
      192L << 20),
  WIDE_CENSUS_V1(
      "wide-census-v1",
      new Shape(2048, 4096, 8192, 64, 2048, 512, 32, 64, 1 << 20, 2050, 640, 40),
      8192,
      256L << 20,
      new SerializationLimits(1000000, 100000, 128, 65536, 2000000, 320L << 20),
      16384,
      32,
      192L << 20,
      32L << 20,
      16L << 20,
      1L << 30);

  public record Shape(
      int files,
      int partitions,
      int edges,
      int depth,
      int arrayWidth,
      int pathCharacters,
      int pathSegments,
      int prefixCharacters,
      int pathCharacterWork,
      int mappingEntries,
      int mappingPathCharacters,
      int mappingPathSegments) {}

  public static final int MAX_RECORD_BYTES = 4 << 20;
  public static final int MAX_ATTEMPTS = 4;
  public static final int MAX_RECONSTRUCTION_PASSES = 65;
  private static final long EDGE_BYTES = 32;
  private static final long CONTROL_BYTES = 4096;
  private static final long TICKET_BYTES = 1024;
  private static final long ATTEMPT_BYTES = 256;
  private final String id;
  private final Shape shape;
  private final int codecEntries;
  private final long mappingWorkBytes;
  private final SerializationLimits serializationLimits;
  private final int maximumLivePartitions;
  private final int maximumPages;
  private final long retainedBytes;
  private final long structuralWorkBytes;
  private final long certificateWorkBytes;
  private final long minimumRootBytes;
  private final String canonical;
  private final String digest;

  RunfilesAdmissionProfile(
      String id,
      Shape shape,
      int codecEntries,
      long mappingWorkBytes,
      SerializationLimits serializationLimits,
      int maximumLivePartitions,
      int maximumPages,
      long retainedBytes,
      long structuralWorkBytes,
      long certificateWorkBytes,
      long minimumRootBytes) {
    this.id = id;
    this.shape = shape;
    this.codecEntries = codecEntries;
    this.mappingWorkBytes = mappingWorkBytes;
    this.serializationLimits = serializationLimits;
    this.maximumLivePartitions = maximumLivePartitions;
    this.maximumPages = maximumPages;
    this.retainedBytes = retainedBytes;
    this.structuralWorkBytes = structuralWorkBytes;
    this.certificateWorkBytes = certificateWorkBytes;
    this.minimumRootBytes = minimumRootBytes;
    if (minimumRootBytes < minimumRequiredRootBytes()) {
      throw new IllegalArgumentException("Runfiles profile cannot admit one complete operation");
    }
    if (certificateWorkBytes != 0
        && certificateWorkBytes < Math.multiplyExact(3, maximumCertificateBytes())) {
      throw new IllegalArgumentException("Runfiles certificate workspace is undercharged");
    }
    // The field order and exact decimal spellings are part of this versioned authority binding.
    canonical =
        "skywalker-runfiles-admission-v1\n"
            + "id="
            + id
            + "\nfiles="
            + shape.files()
            + "\npartitions="
            + shape.partitions()
            + "\nedges="
            + shape.edges()
            + "\ndepth="
            + shape.depth()
            + "\narrayWidth="
            + shape.arrayWidth()
            + "\npathCharacters="
            + shape.pathCharacters()
            + "\npathSegments="
            + shape.pathSegments()
            + "\nprefixCharacters="
            + shape.prefixCharacters()
            + "\npathCharacterWork="
            + shape.pathCharacterWork()
            + "\nmappingEntries="
            + shape.mappingEntries()
            + "\nmappingPathCharacters="
            + shape.mappingPathCharacters()
            + "\nmappingPathSegments="
            + shape.mappingPathSegments()
            + "\nserializationObjects="
            + serializationLimits.maxObjects()
            + "\nserializationMemos="
            + serializationLimits.maxMemoEntries()
            + "\nserializationDepth="
            + serializationLimits.maxDepth()
            + "\nserializationCollectionLength="
            + serializationLimits.maxCollectionLength()
            + "\nserializationCollectionEntries="
            + serializationLimits.maxCollectionEntries()
            + "\nserializationAllocationBytes="
            + serializationLimits.maxAllocationBytes()
            + "\n"
            + "codecEntries="
            + codecEntries
            + "\ncodecNestedDepth=64\ncodecPathCharacters=1024"
            + "\ncodecPathSegments=64\ncodecPrefixCharacters=256\n"
            + "maximumLivePartitions="
            + maximumLivePartitions
            + "\nmaximumPages="
            + maximumPages
            + "\nrecordBytes="
            + MAX_RECORD_BYTES
            + "\nattempts="
            + MAX_ATTEMPTS
            + "\nreconstructionPasses="
            + MAX_RECONSTRUCTION_PASSES
            + "\nmappingWorkBytes="
            + mappingWorkBytes
            + "\nstructuralWorkBytes="
            + structuralWorkBytes
            + "\ncertificateWorkBytes="
            + certificateWorkBytes
            + "\nretainedBytes="
            + retainedBytes
            + "\nminimumRootBytes="
            + minimumRootBytes
            + "\ncontrolBytes=4096\nticketBytes=1024\nattemptBytes=256\ncacheCellBytes=256"
            + "\npartitionBytes=1024\nslotBytes=1024\nedgeBytes="
            + (certificateWorkBytes == 0 ? 0 : EDGE_BYTES)
            + "\ncertificateHeaderBytes=4096\ncertificatePartitionBytes=786\ncertificateEdgeBytes=4"
            + "\nrecordCopyCount=3\npagerRecordCopyCount=3\npagerOverheadBytes=16384\n";
    try {
      digest =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  public static RunfilesAdmissionProfile fromId(String id) {
    for (RunfilesAdmissionProfile profile : values()) {
      if (profile.id.equals(id)) {
        return profile;
      }
    }
    throw new IllegalArgumentException("Unknown runfiles admission profile: " + id);
  }

  public String id() {
    return id;
  }

  public String digest() {
    return digest;
  }

  public String canonical() {
    return canonical;
  }

  public Shape shape() {
    return shape;
  }

  public SerializationLimits serializationLimits() {
    return serializationLimits;
  }

  public int codecEntries() {
    return codecEntries;
  }

  public int codecNestedDepth() {
    return 64;
  }

  public int codecPathCharacters() {
    return 1024;
  }

  public int codecPathSegments() {
    return 64;
  }

  public int codecPrefixCharacters() {
    return 256;
  }

  public long mappingWorkBytes() {
    return mappingWorkBytes;
  }

  public long codecWorkBytes() {
    return serializationLimits.maxAllocationBytes();
  }

  public int maximumLivePartitions() {
    return maximumLivePartitions;
  }

  public int maximumPages() {
    return maximumPages;
  }

  public int maximumTickets() {
    return maximumPages;
  }

  public int maximumRecordBytes() {
    return MAX_RECORD_BYTES;
  }

  public int maximumAttempts() {
    return MAX_ATTEMPTS;
  }

  public int maximumReconstructionPasses() {
    return MAX_RECONSTRUCTION_PASSES;
  }

  public long retainedBytes() {
    return retainedBytes;
  }

  public long minimumRootBytes() {
    return minimumRootBytes;
  }

  public long rebuildWorkBytes() {
    return Math.addExact(
        mappingWorkBytes, Math.addExact(structuralWorkBytes, certificateWorkBytes));
  }

  public long operationBytes(int recordBytes) {
    bounded(recordBytes, MAX_RECORD_BYTES, "record bytes");
    return Math.addExact(codecWorkBytes(), Math.addExact(rebuildWorkBytes(), 3L * recordBytes));
  }

  public long minimumRequiredRootBytes() {
    return Math.addExact(
        retainedBytes,
        Math.addExact(operationBytes(MAX_RECORD_BYTES), 3L * MAX_RECORD_BYTES + 16384));
  }

  /** 4-byte kind, 8-byte ID, 2-byte UTF length + at most 3 * 256 bytes, 4-byte child count. */
  public long maximumCertificateBytes() {
    return Math.addExact(
        4096L, Math.addExact(Math.multiplyExact(786L, shape.partitions()), 4L * shape.edges()));
  }

  public long pageCharge(int partitions, int edges, int cacheCells) {
    bounded(partitions, shape.partitions(), "partitions");
    bounded(edges, shape.edges(), "edges");
    bounded(cacheCells, partitions, "cache cells");
    return Math.addExact(
        1024L,
        Math.addExact(
            Math.multiplyExact(1024L, partitions),
            Math.addExact(edgeCharge(edges), Math.multiplyExact(256L, cacheCells))));
  }

  /** A live weak slot retains its scalar child vector even after its Page has retired. */
  public long slotCharge(int childEdges) {
    bounded(childEdges, shape.edges(), "slot child edges");
    return Math.addExact(1024L, edgeCharge(childEdges));
  }

  private long edgeCharge(int edges) {
    // Preserve the previously validated tiny accounting and admission behavior exactly.
    return certificateWorkBytes == 0 ? 0 : Math.multiplyExact(EDGE_BYTES, edges);
  }

  /**
   * Checked planning algebra; exceeding retainedBytes means refusal, not implicit extra capacity.
   */
  public long retainedCharge(
      long partitionReferences,
      long pageEdges,
      int liveSlots,
      long slotEdges,
      int pages,
      int cacheCells,
      int tickets,
      int attempts) {
    bounded(liveSlots, maximumLivePartitions, "live slots");
    bounded(pages, maximumPages, "pages");
    bounded(tickets, maximumTickets(), "tickets");
    bounded(attempts, MAX_ATTEMPTS, "attempts");
    bounded(cacheCells, Math.multiplyExact(pages, shape.partitions()), "cache cells");
    if (partitionReferences < 0 || pageEdges < 0 || slotEdges < 0) {
      throw new IllegalArgumentException("Negative runfiles retained dimensions");
    }
    long bytes = CONTROL_BYTES;
    bytes =
        Math.addExact(
            bytes, Math.multiplyExact(1024L, Math.addExact(partitionReferences, liveSlots)));
    bytes = Math.addExact(bytes, Math.multiplyExact(1024L, pages));
    bytes = Math.addExact(bytes, Math.multiplyExact(256L, cacheCells));
    bytes = Math.addExact(bytes, Math.multiplyExact(TICKET_BYTES, tickets));
    bytes = Math.addExact(bytes, Math.multiplyExact(ATTEMPT_BYTES, attempts));
    if (certificateWorkBytes != 0) {
      bytes =
          Math.addExact(bytes, Math.multiplyExact(EDGE_BYTES, Math.addExact(pageEdges, slotEdges)));
    }
    return bytes;
  }

  private static void bounded(int value, int maximum, String name) {
    if (value < 0 || value > maximum) {
      throw new IllegalArgumentException("Runfiles profile " + name + " exceeds its bound");
    }
  }
}
