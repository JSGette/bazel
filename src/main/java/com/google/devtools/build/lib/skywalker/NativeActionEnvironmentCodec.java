// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Ordering;
import com.google.devtools.build.lib.actions.ActionEnvironment;
import com.google.devtools.build.lib.actions.ActionEnvironment.SerializationKind;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationDependencyProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits.Admission;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;

/**
 * Exact native action-environment layers in one bounded local memo operation.
 *
 * <p>The enclosing registry must provide audited bounded String, ImmutableMap and ImmutableSet
 * codecs. This codec preserves native simple/compound equality, overlay order, and shared base/map
 * identities. It neither flattens an environment nor reads the process/client environment. The
 * enclosing persistence envelope supplies runtime identity and integrity; this is not a standalone
 * persistent format. Declared allocations and structural limits do not measure all JVM heap bytes.
 */
public final class NativeActionEnvironmentCodec implements ObjectCodec<ActionEnvironment> {
  public static final String FORMAT = "strict-native-action-environment-v1";
  private static final int MAX_LAYERS = 64;
  private static final int MAX_COLLECTION = 65536;

  /** Explicit opt-in; the sorted-set codec supports only natural-order strings. */
  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new NativeActionEnvironmentCodec());
    registry.add(new SortedStringsCodec());
  }

  @Override
  public Class<ActionEnvironment> getEncodedClass() {
    return ActionEnvironment.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(
      SerializationContext context, ActionEnvironment value, CodedOutputStream out)
      throws SerializationException, IOException {
    try {
      write(context, value, out);
    } catch (RuntimeException e) {
      throw new SerializationException("Invalid native action environment", e);
    }
  }

  private void write(SerializationContext context, ActionEnvironment value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(context);
    validateDepth(value, MAX_LAYERS);
    SerializationKind kind = value.serializationKind();
    out.writeUInt32NoTag(kind.ordinal());
    if (kind == SerializationKind.EMPTY) {
      return;
    }
    ImmutableMap<String, String> fixed = stringMap(value.serializationFixedVariables());
    context.serialize(fixed, out);
    if (kind == SerializationKind.COMPOUND) {
      if (fixed.isEmpty() || value.serializationBase() == ActionEnvironment.EMPTY) {
        throw invalid("Noncanonical compound action environment");
      }
      context.serialize(value.serializationBase(), out);
    } else {
      ImmutableSet<String> inherited = stringSet(value.getInheritedEnv());
      if (!(value.getUnsetEnv() instanceof ImmutableSortedSet<?> unset)) {
        throw invalid("Simple action environment requires naturally sorted unset variables");
      }
      checkSortedStrings(unset);
      if (fixed.isEmpty() && inherited.isEmpty() && unset.isEmpty()) {
        throw invalid("Noncanonical empty simple action environment");
      }
      context.serialize(inherited, out);
      context.serialize(unset, out);
    }
  }

  @Override
  public ActionEnvironment deserialize(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    try {
      return read(context, in);
    } catch (RuntimeException e) {
      throw new SerializationException("Invalid native action environment", e);
    }
  }

  private ActionEnvironment read(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    Admission admission = admission(context);
    int tag = in.readUInt32();
    if (tag == SerializationKind.EMPTY.ordinal()) {
      return ActionEnvironment.EMPTY;
    }
    if (tag != SerializationKind.SIMPLE.ordinal() && tag != SerializationKind.COMPOUND.ordinal()) {
      throw invalid("Unknown native action environment tag");
    }
    ImmutableMap<String, String> fixed = stringMap(context.deserialize(in));
    if (tag == SerializationKind.COMPOUND.ordinal()) {
      Object decoded = context.deserialize(in);
      if (!(decoded instanceof ActionEnvironment base)
          || base == ActionEnvironment.EMPTY
          || fixed.isEmpty()) {
        throw invalid("Noncanonical compound action environment");
      }
      // Memo backreferences can hide a deep base from recursive-deserializer depth checks.
      // This bounded, allocation-free walk checks actual layers before constructing another one.
      validateDepth(base, MAX_LAYERS - 1);
      admission.reserveBytes(32);
      return ActionEnvironment.compoundFromSerialization(base, fixed);
    }
    ImmutableSet<String> inherited = stringSet(context.deserialize(in));
    Object decodedUnset = context.deserialize(in);
    if (!(decodedUnset instanceof ImmutableSortedSet<?> unset)) {
      throw invalid("Simple action environment requires naturally sorted unset variables");
    }
    checkSortedStrings(unset);
    if (fixed.isEmpty() && inherited.isEmpty() && unset.isEmpty()) {
      throw invalid("Noncanonical empty simple action environment");
    }
    admission.reserveBytes(40);
    @SuppressWarnings("unchecked")
    ImmutableSortedSet<String> typedUnset = (ImmutableSortedSet<String>) unset;
    return ActionEnvironment.fromSerialization(fixed, inherited, typedUnset);
  }

  private static void validateDepth(ActionEnvironment value, int maximum)
      throws SerializationException {
    for (int depth = 1; ; depth++) {
      if (depth > maximum) {
        throw invalid("Native action environment layer depth exceeds limit");
      }
      SerializationKind kind = value.serializationKind();
      if (kind != SerializationKind.COMPOUND) {
        return;
      }
      value = value.serializationBase();
    }
  }

  @SuppressWarnings("unchecked")
  private static ImmutableMap<String, String> stringMap(Object value)
      throws SerializationException {
    if (!(value instanceof ImmutableMap<?, ?> map) || map.size() > MAX_COLLECTION) {
      throw invalid("Expected bounded action environment map");
    }
    for (var entry : map.entrySet()) {
      if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof String)) {
        throw invalid("Action environment map must contain only strings");
      }
    }
    return (ImmutableMap<String, String>) map;
  }

  @SuppressWarnings("unchecked")
  private static ImmutableSet<String> stringSet(Object value) throws SerializationException {
    if (!(value instanceof ImmutableSet<?> set) || set.size() > MAX_COLLECTION) {
      throw invalid("Expected bounded action environment set");
    }
    for (Object item : set) {
      if (!(item instanceof String)) {
        throw invalid("Action environment set must contain only strings");
      }
    }
    return (ImmutableSet<String>) set;
  }

  private static void checkSortedStrings(ImmutableSortedSet<?> value)
      throws SerializationException {
    if (!value.comparator().equals(Ordering.natural()) || value.size() > MAX_COLLECTION) {
      throw invalid("Unsupported action environment sorted-set comparator or length");
    }
    stringSet(value);
  }

  private static Admission admission(SerializationDependencyProvider context)
      throws SerializationException {
    try {
      Admission result = context.getDependency(Admission.class);
      if (result != null) {
        return result;
      }
    } catch (NullPointerException e) {
      throw new SerializationException("Action environment codec requires bounded admission", e);
    }
    throw invalid("Action environment codec requires bounded admission");
  }

  private static SerializationException invalid(String message) {
    return new SerializationException(message);
  }

  @SuppressWarnings("rawtypes")
  private static final class SortedStringsCodec implements ObjectCodec<ImmutableSortedSet> {
    @Override
    public Class<ImmutableSortedSet> getEncodedClass() {
      return ImmutableSortedSet.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, ImmutableSortedSet value, CodedOutputStream out)
        throws SerializationException, IOException {
      Admission admission = admission(context);
      checkSortedStrings(value);
      admission.reserveCollection(value.size(), 8, 32);
      out.writeUInt32NoTag(value.size());
      for (Object item : value) {
        context.serialize(item, out);
      }
    }

    @Override
    public ImmutableSortedSet<String> deserialize(
        DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      Admission admission = admission(context);
      int count = in.readUInt32();
      int remaining = in.getBytesUntilLimit();
      if (count < 0 || count > MAX_COLLECTION || remaining < 0 || count > remaining) {
        throw invalid("Invalid action environment sorted-set length");
      }
      admission.reserveCollection(count, 32, 128);
      admission.reserveObjects(3);
      var builder = ImmutableSortedSet.<String>naturalOrder();
      String previous = null;
      for (int i = 0; i < count; i++) {
        Object value = context.deserialize(in);
        if (!(value instanceof String text)
            || (previous != null && previous.compareTo(text) >= 0)) {
          throw invalid("Unordered, duplicate or nonstring action environment unset variable");
        }
        builder.add(text);
        previous = text;
      }
      return builder.build();
    }
  }
}
