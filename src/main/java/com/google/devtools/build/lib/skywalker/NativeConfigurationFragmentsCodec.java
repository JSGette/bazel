// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.analysis.config.CompilationMode;
import com.google.devtools.build.lib.analysis.config.Fragment;
import com.google.devtools.build.lib.bazel.rules.BazelRuleClassProvider.StrictActionEnvConfiguration;
import com.google.devtools.build.lib.rules.android.BazelAndroidConfiguration;
import com.google.devtools.build.lib.rules.config.ConfigFeatureFlagConfiguration;
import com.google.devtools.build.lib.rules.objc.ObjcConfiguration;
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
 * Exact materialized fields for four explicitly supported native configuration fragment classes.
 *
 * <p>The enclosing bounded local memo owns fragment identity. Fieldless occurrences are not
 * interned or replaced by constants; no options, collections, fragment cache, or ambient state are
 * reconstructed. Subclasses and every other fragment are rejected. The enclosing authenticated
 * persistence format must bind this schema and the implementation/runtime identity. This is a
 * prerequisite only: it neither constructs a BuildConfigurationValue nor claims its full fragment
 * closure or total JVM heap accounting. The allocation reservations are declared structural costs.
 */
public final class NativeConfigurationFragmentsCodec implements ObjectCodec<Fragment> {
  public static final String FORMAT = "strict-native-scalar-fragments-v1";
  private static final int STRICT_ACTION_ENV = 0;
  private static final int CONFIG_FEATURE_FLAG = 1;
  private static final int BAZEL_ANDROID = 2;
  private static final int OBJC = 3;

  /** Explicit opt-in; this codec must never replace ordinary native fragment serialization. */
  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new NativeConfigurationFragmentsCodec());
  }

  @Override
  public Class<Fragment> getEncodedClass() {
    return Fragment.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(SerializationContext context, Fragment value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(context);
    Class<?> type = value.getClass();
    if (type == StrictActionEnvConfiguration.class) {
      out.writeUInt32NoTag(STRICT_ACTION_ENV);
    } else if (type == ConfigFeatureFlagConfiguration.class) {
      out.writeUInt32NoTag(CONFIG_FEATURE_FLAG);
    } else if (type == BazelAndroidConfiguration.class) {
      out.writeUInt32NoTag(BAZEL_ANDROID);
      out.writeBoolNoTag(((BazelAndroidConfiguration) value).getMergeAndroidManifestPermissions());
    } else if (type == ObjcConfiguration.class) {
      ObjcConfiguration objc = (ObjcConfiguration) value;
      out.writeUInt32NoTag(OBJC);
      out.writeUInt32NoTag(compilationCode(objc.getCompilationMode()));
      out.writeBoolNoTag(objc.deviceDebugEntitlementsForSerialization());
      out.writeBoolNoTag(objc.disallowSdkFrameworksAttributes());
      out.writeBoolNoTag(objc.alwayslinkByDefault());
      out.writeBoolNoTag(objc.stripExecutableSafely());
      out.writeBoolNoTag(objc.builtinObjcStripAction());
      out.writeBoolNoTag(!objc.shouldInclude());
    } else {
      throw invalid("Unsupported native configuration fragment implementation");
    }
  }

  @Override
  public Fragment deserialize(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    Admission admission = admission(context);
    return switch (in.readUInt32()) {
      case STRICT_ACTION_ENV -> {
        admission.reserveBytes(16);
        yield StrictActionEnvConfiguration.fromSerialization();
      }
      case CONFIG_FEATURE_FLAG -> {
        admission.reserveBytes(16);
        yield ConfigFeatureFlagConfiguration.fromSerialization();
      }
      case BAZEL_ANDROID -> {
        boolean mergePermissions = readBoolean(in);
        admission.reserveBytes(16);
        yield BazelAndroidConfiguration.fromSerialization(mergePermissions);
      }
      case OBJC -> {
        CompilationMode mode = compilationMode(in.readUInt32());
        boolean debugEntitlements = readBoolean(in);
        boolean disallowFrameworks = readBoolean(in);
        boolean alwayslink = readBoolean(in);
        boolean stripSafely = readBoolean(in);
        boolean builtinStrip = readBoolean(in);
        boolean disabled = readBoolean(in);
        admission.reserveBytes(32);
        yield ObjcConfiguration.fromSerialization(
            mode,
            debugEntitlements,
            disallowFrameworks,
            alwayslink,
            stripSafely,
            builtinStrip,
            disabled);
      }
      default -> throw invalid("Unknown native configuration fragment tag");
    };
  }

  private static int compilationCode(CompilationMode mode) throws SerializationException {
    if (mode == null) {
      throw invalid("Null native fragment compilation mode");
    }
    return switch (mode) {
      case FASTBUILD -> 0;
      case DBG -> 1;
      case OPT -> 2;
    };
  }

  private static CompilationMode compilationMode(int code) throws SerializationException {
    return switch (code) {
      case 0 -> CompilationMode.FASTBUILD;
      case 1 -> CompilationMode.DBG;
      case 2 -> CompilationMode.OPT;
      default -> throw invalid("Unknown native fragment compilation mode");
    };
  }

  private static boolean readBoolean(CodedInputStream in)
      throws SerializationException, IOException {
    int value = in.readRawByte() & 255;
    if (value > 1) {
      throw invalid("Noncanonical native fragment boolean");
    }
    return value != 0;
  }

  private static Admission admission(SerializationDependencyProvider context)
      throws SerializationException {
    try {
      Admission result = context.getDependency(Admission.class);
      if (result != null) {
        return result;
      }
    } catch (NullPointerException e) {
      throw new SerializationException("Native fragment codec requires bounded admission", e);
    }
    throw invalid("Native fragment codec requires bounded admission");
  }

  private static SerializationException invalid(String message) {
    return new SerializationException(message);
  }
}
