// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedNestedSet;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.collection;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.typed;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.Depset;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.packages.StarlarkInfo;
import com.google.devtools.build.lib.packages.StarlarkInfoNoSchema;
import com.google.devtools.build.lib.packages.StarlarkInfoWithSchema;
import com.google.devtools.build.lib.packages.StarlarkProvider;
import com.google.devtools.build.lib.skyframe.BzlLoadValue;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import net.starlark.java.eval.Starlark;

/**
 * Admitted local serialization for a finite exported-provider field subset.
 *
 * <p>Each operation borrows explicitly resolved BUILD-context definitions. The reader checks each
 * referenced module's transitive digest and native exported symbol before decoding that provider's
 * fields. Missing definitions produce a typed dependency request; this codec never loads a module,
 * calls a provider initializer, or consults a graph/cache. Callers own definition lifetime and
 * memory separately. The codec retains no definitions or operation state.
 *
 * <p>Supported fields are strings, booleans, None, labels, ordinary artifacts,
 * artifact/string/label depsets, and other supported exported providers. Native nested-set topology
 * and aliases share one admitted memo context. Containers, functions, custom missing-field
 * messages, unexported providers, and non-BUILD definition contexts are rejected. This is not a
 * complete configured-target codec or a production pager. Callers must authenticate records and
 * supply quiescent native values.
 */
public final class NativeStarlarkInfoCodec {
  private static final byte[] MAGIC = {'S', 'W', 'S', 'I', 1};
  private static final int HEADER_BYTES = MAGIC.length + 32;
  private static final int MAX_FIELDS = 1024;
  private static final int MAX_DEFINITIONS = 64;
  private static final String FORMAT = "strict-exported-starlark-info-v1";
  private static final Class<?>[] ELEMENT_CLASSES = {
    String.class, Artifact.class, String.class, Label.class
  };
  private static final Depset.ElementType[] ELEMENT_TYPES = {
    Depset.ElementType.EMPTY,
    Depset.ElementType.of(Artifact.class),
    Depset.ElementType.STRING,
    Depset.ElementType.of(Label.class)
  };
  private final FileSystem fileSystem;
  private final SerializationLimits limits;
  private final int maximumRecordBytes;
  private final ObjectCodecRegistry registry;
  private final byte[] identity;

  public NativeStarlarkInfoCodec(
      FileSystem fileSystem,
      Iterable<Class<? extends FragmentOptions>> optionClasses,
      String runtimeIdentity,
      SerializationLimits limits,
      int maximumRecordBytes) {
    this.fileSystem = Objects.requireNonNull(fileSystem);
    this.limits = Objects.requireNonNull(limits);
    if (maximumRecordBytes < 256 || maximumRecordBytes > (64 << 20)) {
      throw new IllegalArgumentException("Invalid Starlark provider record limit");
    }
    this.maximumRecordBytes = maximumRecordBytes;
    var options = NativeBuildOptionsCodec.forSnapshots(optionClasses, runtimeIdentity);
    var builder =
        ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false).computeChecksum(true);
    NativeAnalysisObjectCodecs.addTo(builder, options);
    builder.addReferenceConstant(Starlark.NONE);
    builder.addReferenceConstant(Boolean.TRUE);
    builder.addReferenceConstant(Boolean.FALSE);
    builder.add(
        typed(
            StarlarkProvider.class,
            NativeStarlarkInfoCodec::writeProvider,
            NativeStarlarkInfoCodec::readProvider));
    builder.add(
        typed(
            StarlarkInfo.class,
            NativeStarlarkInfoCodec::writeInfo,
            NativeStarlarkInfoCodec::readInfo));
    builder.add(
        typed(
            Depset.class,
            NativeStarlarkInfoCodec::writeDepset,
            NativeStarlarkInfoCodec::readDepset));
    registry = builder.build();
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (String component :
          new String[] {
            FORMAT,
            NativeAnalysisObjectCodecs.FORMAT,
            options.formatId(),
            fileSystem.getClass().getName(),
            fileSystem.getDigestFunction().toString()
          }) {
        byte[] bytes = component.getBytes(StandardCharsets.UTF_8);
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
      }
      digest.update(Objects.requireNonNull(registry.getChecksum()));
      identity = digest.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public String formatId() {
    return FORMAT + ":" + HexFormat.of().formatHex(identity);
  }

  private record Definitions(ImmutableMap<BzlLoadValue.Key, BzlLoadValue> values) {}

  private NativeAnalysisObjectCodecs.Operation operation(
      ImmutableMap<BzlLoadValue.Key, BzlLoadValue> definitions) throws SerializationException {
    if (definitions.size() > MAX_DEFINITIONS) {
      throw invalid("Too many explicitly supplied provider definitions");
    }
    // Borrowed, not copied; no module collection is stored on this codec or in a global cache.
    return NativeAnalysisObjectCodecs.operation(
        registry,
        fileSystem,
        limits,
        true,
        ImmutableClassToInstanceMap.of(Definitions.class, new Definitions(definitions)));
  }

  public void write(
      StarlarkInfo value,
      ImmutableMap<BzlLoadValue.Key, BzlLoadValue> definitions,
      OutputStream destination)
      throws SerializationException, IOException {
    var operation = operation(definitions);
    var output = new LimitedOutput(destination, maximumRecordBytes);
    output.write(MAGIC);
    output.write(identity);
    operation.serializeMemoizedToStream(Objects.requireNonNull(value), output, 256);
  }

  public StarlarkInfo read(byte[] record, ImmutableMap<BzlLoadValue.Key, BzlLoadValue> definitions)
      throws SerializationException {
    if (record == null
        || record.length < HEADER_BYTES
        || record.length > maximumRecordBytes
        || !Arrays.equals(record, 0, MAGIC.length, MAGIC, 0, MAGIC.length)
        || !Arrays.equals(record, MAGIC.length, HEADER_BYTES, identity, 0, identity.length)) {
      throw invalid("Starlark provider record length or schema/runtime differs");
    }
    var operation = operation(definitions);
    Object result = operation.deserializeMemoized(operation.copyInput(record, HEADER_BYTES));
    if (!(result instanceof StarlarkInfo info)) {
      throw invalid("Starlark provider envelope has the wrong root");
    }
    return info;
  }

  /** An explicit missing prerequisite; callers may resolve it and retry with fresh admission. */
  public static final class MissingDefinitionException extends SerializationException {
    private final BzlLoadValue.Key key;

    private MissingDefinitionException(BzlLoadValue.Key key) {
      super("Missing explicit Starlark definition: " + key.getLabel());
      this.key = key;
    }

    public BzlLoadValue.Key key() {
      return key;
    }
  }

  private static BzlLoadValue definition(Definitions definitions, BzlLoadValue.Key key)
      throws SerializationException {
    BzlLoadValue result = definitions.values().get(key);
    if (result == null) {
      throw new MissingDefinitionException(key);
    }
    if (result.getTransitiveDigest().length != 32) {
      throw invalid("Unsupported Starlark definition digest length");
    }
    return result;
  }

  private static void writeProvider(
      SerializationContext c, StarlarkProvider value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(c).reserveObjects(2);
    admission(c).reserveBytes(256);
    if (!value.isExported()) {
      throw invalid("Unexported provider has no recoverable definition");
    }
    var key = value.getKey();
    var bzlKey = BzlLoadValue.keyForBuild(key.getExtensionLabel());
    if (!key.equals(new StarlarkProvider.Key(bzlKey, key.getExportedName()))) {
      throw invalid("Only BUILD-context provider definitions are supported");
    }
    var definition = definition(c.getDependency(Definitions.class), bzlKey);
    if (definition.getModule().getGlobal(key.getExportedName()) != value) {
      throw invalid("Provider is not the supplied definition's native exported symbol");
    }
    c.serialize(key.getExtensionLabel(), out);
    c.serialize(key.getExportedName(), out);
    c.serialize(HexFormat.of().formatHex(definition.getTransitiveDigest()), out);
  }

  private static StarlarkProvider readProvider(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    Label label = NativeAnalysisObjectCodecs.read(c, in, Label.class);
    String name = NativeAnalysisObjectCodecs.read(c, in, String.class);
    String digest = NativeAnalysisObjectCodecs.read(c, in, String.class);
    admission(c).reserveObjects(2);
    admission(c).reserveBytes(256);
    var key = BzlLoadValue.keyForBuild(label);
    var definition = definition(c.getDependency(Definitions.class), key);
    if (!digest.equals(HexFormat.of().formatHex(definition.getTransitiveDigest()))) {
      throw invalid("Starlark definition transitive digest changed");
    }
    Object symbol = definition.getModule().getGlobal(name);
    if (!(symbol instanceof StarlarkProvider provider)
        || !provider.isExported()
        || !provider.getKey().equals(new StarlarkProvider.Key(key, name))) {
      throw invalid("Starlark definition no longer exports the requested native provider");
    }
    return provider;
  }

  private static void writeInfo(SerializationContext c, StarlarkInfo value, CodedOutputStream out)
      throws SerializationException, IOException {
    if (!(value.getProvider() instanceof StarlarkProvider)
        || !(value instanceof StarlarkInfoWithSchema
            || value.getClass() == StarlarkInfoNoSchema.class)) {
      throw invalid("Unsupported provider type or custom field-error semantics");
    }
    fields(admission(c), value.getFieldCountForSerialization(), 48);
    c.serialize(value.getProvider(), out);
    var names = value.getFieldNames();
    out.writeUInt32NoTag(names.size());
    for (String name : names) {
      Object field = value.getValue(name);
      requireField(field);
      c.serialize(name, out);
      c.serialize(field, out);
    }
  }

  private static StarlarkInfo readInfo(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    StarlarkProvider provider = NativeAnalysisObjectCodecs.read(c, in, StarlarkProvider.class);
    int size = in.readUInt32();
    fields(admission(c), size, 96);
    int schemaSize = provider.getFields() == null ? size : provider.getFields().size();
    fields(admission(c), schemaSize, 24);
    var fields = ImmutableMap.<String, Object>builderWithExpectedSize(size);
    String previous = null;
    for (int i = 0; i < size; i++) {
      String name = NativeAnalysisObjectCodecs.read(c, in, String.class);
      if (previous != null && previous.compareTo(name) >= 0) {
        throw invalid("Noncanonical or duplicate provider field name");
      }
      Object field = c.deserialize(in);
      requireField(field);
      fields.put(name, field);
      previous = name;
    }
    return StarlarkInfo.createFromSerialization(provider, fields.buildOrThrow());
  }

  private static void fields(SerializationLimits.Admission admission, int size, int bytes)
      throws SerializationException {
    if (size < 0 || size > MAX_FIELDS) {
      throw invalid("Starlark provider field count exceeds limit");
    }
    collection(admission, size, bytes, 128);
  }

  private static void requireField(Object value) throws SerializationException {
    if (!(value instanceof String
        || value instanceof Boolean
        || value == Starlark.NONE
        || value instanceof Label
        || value instanceof Artifact
        || value instanceof Depset
        || value instanceof StarlarkInfo)) {
      throw invalid("Unsupported Starlark provider field type");
    }
  }

  private static void writeDepset(SerializationContext c, Depset value, CodedOutputStream out)
      throws SerializationException, IOException {
    int type = -1;
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(24);
    var elementType = value.getElementType();
    for (int i = 0; i < ELEMENT_TYPES.length; i++) {
      if (elementType.equals(ELEMENT_TYPES[i])) {
        type = i;
        break;
      }
    }
    if (type < 0) {
      throw invalid("Unsupported Starlark depset element type");
    }
    out.writeUInt32NoTag(type);
    c.serialize(value.getSet(), out);
    checkedNestedSet(c, value.getSet(), ELEMENT_CLASSES[type]);
  }

  private static Depset readDepset(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    int type = in.readUInt32();
    if (type < 0 || type >= ELEMENT_CLASSES.length) {
      throw invalid("Unknown Starlark depset element type");
    }
    NestedSet<?> set = NativeAnalysisObjectCodecs.read(c, in, NestedSet.class);
    if ((type == 0) != set.isEmpty()) {
      throw invalid("Noncanonical Starlark depset type for empty set");
    }
    admission(c).reserveBytes(32);
    return wrapDepset(c, set, ELEMENT_CLASSES[type]);
  }

  private static <T> Depset wrapDepset(DeserializationContext c, NestedSet<?> set, Class<T> type)
      throws SerializationException {
    return Depset.of(type, checkedNestedSet(c, set, type));
  }

  private static final class LimitedOutput extends OutputStream {
    private final OutputStream destination;
    private int remaining;

    LimitedOutput(OutputStream destination, int limit) {
      this.destination = Objects.requireNonNull(destination);
      remaining = limit;
    }

    @Override
    public void write(int value) throws IOException {
      if (remaining == 0) {
        throw new IOException("Starlark provider record exceeds byte limit");
      }
      remaining--;
      destination.write(value);
    }

    @Override
    public void write(byte[] data, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, data.length);
      if (length > remaining) {
        throw new IOException("Starlark provider record exceeds byte limit");
      }
      remaining -= length;
      destination.write(data, offset, length);
    }
  }
}
