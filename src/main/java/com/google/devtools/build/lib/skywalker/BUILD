load("@rules_java//java:defs.bzl", "java_library")

package(
    default_applicable_licenses = ["//:license"],
    default_visibility = ["//src:__subpackages__"],
)

filegroup(
    name = "srcs",
    srcs = glob(["*"]),
)

java_library(
    name = "command_disk_graph",
    srcs = [
        "BoundedOpaqueGraphCodec.java",
        "CommandDiskGraphSession.java",
    ],
    deps = [
        ":action_value_pager",
        ":byte_budget",
        ":completion_store",
        ":native_action_graph",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/skyframe",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//src/main/java/com/google/devtools/build/skyframe/experimental:disk_graph",
        "//third_party/java/guava:concurrent",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "runfiles_admission_profile",
    srcs = ["RunfilesAdmissionProfile.java"],
    deps = ["//src/main/java/com/google/devtools/build/lib/skyframe/serialization"],
)

java_library(
    name = "native_runfiles_identity_adapter",
    srcs = ["NativeRunfilesIdentityAdapter.java"],
    deps = [
        ":byte_budget",
        ":completion_store",
        ":native_runfiles_value_codec",
        ":runfiles_admission_profile",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_data",
        "//src/main/java/com/google/devtools/build/lib/actions:artifacts",
        "//src/main/java/com/google/devtools/build/lib/actions:file_metadata",
        "//src/main/java/com/google/devtools/build/lib/actions:runfiles_metadata",
        "//src/main/java/com/google/devtools/build/lib/actions:runfiles_tree",
        "//src/main/java/com/google/devtools/build/lib/analysis:analysis_core",
        "//src/main/java/com/google/devtools/build/lib/analysis:runfiles",
        "//src/main/java/com/google/devtools/build/lib/analysis:symlink_entry",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_configuration",
        "//src/main/java/com/google/devtools/build/lib/collect/nestedset",
        "//src/main/java/com/google/devtools/build/lib/skyframe:action_execution_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//third_party/java/guava:collect",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "native_runfiles_value_codec",
    srcs = ["NativeRunfilesValueCodec.java"],
    deps = [
        ":native_analysis_object_codecs",
        ":native_build_options_codec",
        ":runfiles_admission_profile",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_data",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_key",
        "//src/main/java/com/google/devtools/build/lib/actions:artifacts",
        "//src/main/java/com/google/devtools/build/lib/actions:file_metadata",
        "//src/main/java/com/google/devtools/build/lib/actions:runfiles_metadata",
        "//src/main/java/com/google/devtools/build/lib/actions:runfiles_tree",
        "//src/main/java/com/google/devtools/build/lib/analysis:analysis_core",
        "//src/main/java/com/google/devtools/build/lib/analysis:runfiles",
        "//src/main/java/com/google/devtools/build/lib/analysis:symlink_entry",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_configuration",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_options",
        "//src/main/java/com/google/devtools/build/lib/collect/nestedset",
        "//src/main/java/com/google/devtools/build/lib/skyframe:action_execution_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//third_party/java/guava:collect",
        "//third_party/java/jsr305_annotations",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_configuration_graph_codec",
    srcs = ["NativeConfigurationGraphCodec.java"],
    deps = [
        ":native_action_environment_codec",
        ":native_analysis_object_codecs",
        ":native_android_configuration_codec",
        ":native_apple_configuration_codec",
        ":native_build_configuration_value_codec",
        ":native_build_option_details_codec",
        ":native_build_options_codec",
        ":native_configuration_auxiliary_codecs",
        ":native_configuration_fragments_codec",
        ":native_cpp_configuration_codec",
        ":native_java_configuration_codec",
        ":native_platform_configuration_codec",
        ":native_proto_configuration_codec",
        ":native_shell_and_coverage_fragment_codecs",
        ":native_starlark_configuration_codecs",
        ":native_test_configuration_codec",
        "//src/main/java/com/google/devtools/build/lib/analysis:blaze_directories",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_configuration",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_options",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//src/main/java/com/google/devtools/build/skyframe/experimental:disk_graph",
    ],
)

java_library(
    name = "native_starlark_configuration_codecs",
    srcs = ["NativeStarlarkConfigurationCodecs.java"],
    deps = [
        ":native_analysis_object_codecs",
        ":native_build_options_codec",
        "//src/main/java/com/google/devtools/build/lib/analysis:starlark/starlark_build_settings_details_value",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:scope",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/packages",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/net/starlark/java/eval",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_configuration_auxiliary_codecs",
    srcs = ["NativeConfigurationAuxiliaryCodecs.java"],
    deps = [
        ":native_analysis_object_codecs",
        "//src/main/java/com/google/devtools/build/lib/actions:artifacts",
        "//src/main/java/com/google/devtools/build/lib/actions:commandline_limits",
        "//src/main/java/com/google/devtools/build/lib/analysis:blaze_directories",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_configuration",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:feature_set",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_cpp_configuration_codec",
    srcs = ["NativeCppConfigurationCodec.java"],
    deps = [
        ":native_analysis_object_codecs",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:compilation_mode",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/rules/cpp",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//third_party/java/guava:collect",
        "//third_party/java/jsr305_annotations",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_platform_configuration_codec",
    srcs = ["NativePlatformConfigurationCodec.java"],
    deps = [
        ":native_analysis_object_codecs",
        "//src/main/java/com/google/devtools/build/lib/analysis:platform_configuration",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/util",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "mutable_generation_registry",
    srcs = ["MutableGenerationRegistry.java"],
    deps = [
        ":byte_budget",
        ":completion_store",
        "//third_party/java/guava:concurrent",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "native_configured_target_publisher",
    srcs = ["NativeConfiguredTargetPublisher.java"],
    deps = [
        ":byte_budget",
        ":completion_store",
        ":mutable_generation_registry",
        ":native_configured_target_generation_adapter",
        ":native_configured_target_value_codec",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_key",
        "//src/main/java/com/google/devtools/build/lib/analysis:analysis_core",
        "//src/main/java/com/google/devtools/build/lib/analysis:configured_target",
        "//src/main/java/com/google/devtools/build/lib/analysis:configured_target_value",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_options",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/skyframe:configured_target_key",
        "//src/main/java/com/google/devtools/build/lib/skyframe:rule_configured_target_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe/config",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//src/main/java/com/google/devtools/build/skyframe/experimental:mutable_value_read_bridge",
        "//third_party/java/guava:annotations",
        "//third_party/java/guava:concurrent",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "native_configured_target_generation_adapter",
    srcs = ["NativeConfiguredTargetGenerationAdapter.java"],
    deps = [
        ":byte_budget",
        ":completion_store",
        ":mutable_generation_registry",
        ":native_configured_target_value_codec",
        "//src/main/java/com/google/devtools/build/lib/skyframe:rule_configured_target_value",
    ],
)

java_library(
    name = "native_proto_configuration_codec",
    srcs = ["NativeProtoConfigurationCodec.java"],
    deps = [
        ":native_analysis_object_codecs",
        "//src/main/java/com/google/devtools/build/lib/rules/proto",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_configured_target_value_codec",
    srcs = ["NativeConfiguredTargetValueCodec.java"],
    deps = [
        ":native_analysis_object_codecs",
        ":native_build_options_codec",
        "//src/main/java/com/google/devtools/build/lib/actions:action_input_prefetcher",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_key",
        "//src/main/java/com/google/devtools/build/lib/actions:artifacts",
        "//src/main/java/com/google/devtools/build/lib/analysis:analysis_core",
        "//src/main/java/com/google/devtools/build/lib/analysis:file_provider",
        "//src/main/java/com/google/devtools/build/lib/analysis:provider_collection",
        "//src/main/java/com/google/devtools/build/lib/analysis:runfiles",
        "//src/main/java/com/google/devtools/build/lib/analysis:runfiles_provider",
        "//src/main/java/com/google/devtools/build/lib/analysis:symlink_entry",
        "//src/main/java/com/google/devtools/build/lib/analysis:test/instrumented_files_info",
        "//src/main/java/com/google/devtools/build/lib/analysis:transitive_info_provider_map",
        "//src/main/java/com/google/devtools/build/lib/analysis:transitive_info_provider_map_builder",
        "//src/main/java/com/google/devtools/build/lib/analysis:transitive_info_provider_map_impl",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:config_matching_provider",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_options",
        "//src/main/java/com/google/devtools/build/lib/analysis/constraints:environment_collection",
        "//src/main/java/com/google/devtools/build/lib/analysis/constraints:supported_environments",
        "//src/main/java/com/google/devtools/build/lib/analysis/constraints:supported_environments_provider",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/collect/nestedset",
        "//src/main/java/com/google/devtools/build/lib/packages",
        "//src/main/java/com/google/devtools/build/lib/packages:package_specification",
        "//src/main/java/com/google/devtools/build/lib/packages:provider",
        "//src/main/java/com/google/devtools/build/lib/packages:rule_class_id",
        "//src/main/java/com/google/devtools/build/lib/skyframe:configured_target_key",
        "//src/main/java/com/google/devtools/build/lib/skyframe:rule_configured_target_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/net/starlark/java/eval",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_shell_and_coverage_fragment_codecs",
    srcs = ["NativeShellAndCoverageFragmentCodecs.java"],
    deps = [
        ":native_build_options_codec",
        "//src/main/java/com/google/devtools/build/lib/analysis:shell_configuration",
        "//src/main/java/com/google/devtools/build/lib/analysis:test/coverage_configuration",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_configuration_fragments_codec",
    srcs = ["NativeConfigurationFragmentsCodec.java"],
    deps = [
        "//src/main/java/com/google/devtools/build/lib/analysis/config:compilation_mode",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment",
        "//src/main/java/com/google/devtools/build/lib/bazel/rules:bazel_rule_class_provider",
        "//src/main/java/com/google/devtools/build/lib/rules/android",
        "//src/main/java/com/google/devtools/build/lib/rules/config",
        "//src/main/java/com/google/devtools/build/lib/rules/objc",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_action_environment_codec",
    srcs = ["NativeActionEnvironmentCodec.java"],
    deps = [
        "//src/main/java/com/google/devtools/build/lib/actions:action_environment",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_starlark_info_codec",
    srcs = ["NativeStarlarkInfoCodec.java"],
    deps = [
        ":native_analysis_object_codecs",
        ":native_build_options_codec",
        "//src/main/java/com/google/devtools/build/lib/actions:artifacts",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_options",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/collect/nestedset",
        "//src/main/java/com/google/devtools/build/lib/packages:provider",
        "//src/main/java/com/google/devtools/build/lib/skyframe:bzl_load_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/net/starlark/java/eval",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_analysis_object_codecs",
    srcs = ["NativeAnalysisObjectCodecs.java"],
    deps = [
        ":native_build_options_codec",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_data",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_key",
        "//src/main/java/com/google/devtools/build/lib/actions:artifact_owner",
        "//src/main/java/com/google/devtools/build/lib/actions:artifacts",
        "//src/main/java/com/google/devtools/build/lib/analysis:starlark/starlark_build_settings_details_value",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_options",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_factory",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:scope",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/cmdline:LabelValidator",
        "//src/main/java/com/google/devtools/build/lib/collect/nestedset",
        "//src/main/java/com/google/devtools/build/lib/packages",
        "//src/main/java/com/google/devtools/build/lib/packages:package_specification",
        "//src/main/java/com/google/devtools/build/lib/skyframe:configured_target_key",
        "//src/main/java/com/google/devtools/build/lib/skyframe/config",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//src/main/java/net/starlark/java/eval",
        "//third_party/java/guava:collect",
        "//third_party/java/jsr305_annotations",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_build_options_codec",
    srcs = [
        "NativeBuildOptionsCodec.java",
        "RawOptionValueState.java",
    ],
    deps = [
        "//src/main/java/com/google/devtools/build/lib/analysis:test/test_sharding_strategy",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_option_details",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_options",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:execution_info_modifier",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_options",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:per_label_options",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:run_under",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/packages",
        "//src/main/java/com/google/devtools/build/lib/rules/apple",
        "//src/main/java/com/google/devtools/build/lib/skyframe/config:platform_mapping_key",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/util",
        "//src/main/java/com/google/devtools/build/lib/util:env_var",
        "//src/main/java/com/google/devtools/build/lib/util:pair",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//src/main/java/com/google/devtools/common/options",
        "//src/main/java/net/starlark/java/eval",
        "//third_party/java/guava:collect",
        "//third_party/java/jsr305_annotations",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_repository_graph_codec",
    srcs = ["NativeRepositoryGraphCodec.java"],
    deps = [
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/rules:repository/repository_directory_value",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//src/main/java/com/google/devtools/build/skyframe/experimental:disk_graph",
    ],
)

java_library(
    name = "native_semantics_graph_codec",
    srcs = ["NativeSemanticsGraphCodec.java"],
    deps = [
        "//src/main/java/com/google/devtools/build/lib/packages/semantics",
        "//src/main/java/com/google/devtools/build/lib/skyframe:precomputed_value",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//src/main/java/com/google/devtools/build/skyframe/experimental:disk_graph",
        "//src/main/java/net/starlark/java/eval",
        "//third_party/java/guava:collect",
    ],
)

java_library(
    name = "native_timing_recorder",
    srcs = ["SkyWalkerNativeTimingRecorder.java"],
    deps = [
        "//src/main/java/com/google/devtools/build/lib/actions:action_input_prefetcher",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_data",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_key",
        "//src/main/java/com/google/devtools/build/lib/actions:artifacts",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_options",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/skyframe:configured_target_key",
        "//src/main/java/com/google/devtools/build/lib/skyframe:workspace_status_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe/config",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "native_timing_module",
    srcs = ["SkyWalkerNativeTimingModule.java"],
    deps = [
        ":native_timing_recorder",
        "//src/main/java/com/google/devtools/build/lib/actions:action_input_prefetcher",
        "//src/main/java/com/google/devtools/build/lib/buildtool:build_request",
        "//src/main/java/com/google/devtools/build/lib/buildtool:build_request_options",
        "//src/main/java/com/google/devtools/build/lib/exec:module_action_context_registry",
        "//src/main/java/com/google/devtools/build/lib/runtime:blaze_command_cluster",
        "//src/main/java/com/google/devtools/build/lib/skyframe:skyframe_core",
        "//src/main/java/com/google/devtools/build/lib/util:abrupt_exit_exception",
        "//src/main/java/com/google/devtools/build/lib/util:detailed_exit_code",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/common/options",
        "//src/main/protobuf:failure_details_java_proto",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "native_traversal_graph_codec",
    srcs = ["NativeTraversalGraphCodec.java"],
    deps = [
        ":native_artifact_graph_codec",
        "//src/main/java/com/google/devtools/build/lib/actions:artifacts",
        "//src/main/java/com/google/devtools/build/lib/actions:file_metadata",
        "//src/main/java/com/google/devtools/build/lib/actions:has_digest",
        "//src/main/java/com/google/devtools/build/lib/collect/nestedset",
        "//src/main/java/com/google/devtools/build/lib/skyframe:artifact_function",
        "//src/main/java/com/google/devtools/build/lib/skyframe:recursive_filesystem_traversal",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//src/main/java/com/google/devtools/build/skyframe/experimental:disk_graph",
    ],
)

java_library(
    name = "native_graph_metadata_codec",
    srcs = ["NativeGraphMetadataCodec.java"],
    deps = [
        "//src/main/java/com/google/devtools/build/lib/actions:file_metadata",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/packages:build_file_name",
        "//src/main/java/com/google/devtools/build/lib/pkgcache",
        "//src/main/java/com/google/devtools/build/lib/skyframe:containing_package_lookup_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe:directory_listing_state_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe:directory_listing_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe:dirents",
        "//src/main/java/com/google/devtools/build/lib/skyframe:filesystem_keys",
        "//src/main/java/com/google/devtools/build/lib/skyframe:ignored_subdirectories_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe:package_lookup_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe:precomputed_value",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//src/main/java/com/google/devtools/build/skyframe",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//src/main/java/com/google/devtools/build/skyframe/experimental:disk_graph",
        "//third_party/java/guava:collect",
    ],
)

java_library(
    name = "byte_budget",
    srcs = ["ByteBudget.java"],
    deps = [
        "//third_party/java/guava:concurrent",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "completion_store",
    srcs = ["SqliteCompletionStore.java"],
    runtime_deps = ["@skywalker_sqlite_jdbc//jar"],
    deps = [
        ":byte_budget",
        "//third_party/java/guava:concurrent",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "package_value_page_codec",
    srcs = ["NativePackageValuePageCodec.java"],
    deps = [
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/packages",
        "//src/main/java/com/google/devtools/build/lib/skyframe:package_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//third_party/java/guava:collect",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "action_value_pager",
    srcs = [
        "ActionExecutionValuePageCodec.java",
        "ActionRunfilesPaging.java",
        "SkyWalkerActionValuePager.java",
    ],
    deps = [
        ":byte_budget",
        ":completion_store",
        ":native_runfiles_identity_adapter",
        ":native_runfiles_value_codec",
        ":runfiles_admission_profile",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_data",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_key",
        "//src/main/java/com/google/devtools/build/lib/actions:artifact_owner",
        "//src/main/java/com/google/devtools/build/lib/actions:artifacts",
        "//src/main/java/com/google/devtools/build/lib/actions:file_metadata",
        "//src/main/java/com/google/devtools/build/lib/actions:runfiles_metadata",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_options",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_options",
        "//src/main/java/com/google/devtools/build/lib/collect/nestedset",
        "//src/main/java/com/google/devtools/build/lib/pkgcache:package_path_codec_dependencies",
        "//src/main/java/com/google/devtools/build/lib/skyframe:action_execution_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe:sky_functions",
        "//src/main/java/com/google/devtools/build/lib/skyframe:tree_artifact_value",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//third_party/java/guava:collect",
        "//third_party/java/guava:concurrent",
        "//third_party/java/guava:hash",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "package_value_pager",
    srcs = ["SkyWalkerPackageValuePager.java"],
    deps = [
        ":byte_budget",
        ":completion_store",
        ":package_value_page_codec",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/packages",
        "//src/main/java/com/google/devtools/build/lib/skyframe:package_value",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//third_party/java/guava:concurrent",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "native_action_graph",
    srcs = [
        "NativeActionGraphAdapter.java",
        "NativeActionGraphCodec.java",
    ],
    deps = [
        ":action_value_pager",
        ":completion_store",
        ":native_analysis_object_codecs",
        ":native_build_options_codec",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_data",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_key",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_options",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_options",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/skyframe:configured_target_key",
        "//src/main/java/com/google/devtools/build/lib/skyframe/config",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//src/main/java/com/google/devtools/build/skyframe/experimental:disk_graph",
        "//third_party/java/guava:collect",
        "//third_party/java/guava:concurrent",
    ],
)

java_library(
    name = "native_artifact_graph_codec",
    srcs = ["NativeArtifactGraphCodec.java"],
    deps = [
        ":native_action_graph",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_data",
        "//src/main/java/com/google/devtools/build/lib/actions:action_lookup_key",
        "//src/main/java/com/google/devtools/build/lib/actions:artifact_owner",
        "//src/main/java/com/google/devtools/build/lib/actions:artifacts",
        "//src/main/java/com/google/devtools/build/lib/actions:file_metadata",
        "//src/main/java/com/google/devtools/build/lib/skyframe:artifact_function",
        "//src/main/java/com/google/devtools/build/lib/skyframe:configured_target_key",
        "//src/main/java/com/google/devtools/build/lib/util:detailed_exit_code",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/main/java/com/google/devtools/build/lib/vfs:pathfragment",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//src/main/java/com/google/devtools/build/skyframe/experimental:disk_graph",
        "//src/main/protobuf:failure_details_java_proto",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_test_configuration_codec",
    srcs = ["NativeTestConfigurationCodec.java"],
    deps = [
        "//src/main/java/com/google/devtools/build/lib/analysis:test/test_configuration",
        "//src/main/java/com/google/devtools/build/lib/packages",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_android_configuration_codec",
    srcs = ["NativeAndroidConfigurationCodec.java"],
    deps = [
        ":native_analysis_object_codecs",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/rules/android",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_apple_configuration_codec",
    srcs = ["NativeAppleConfigurationCodec.java"],
    deps = [
        ":native_analysis_object_codecs",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/rules/apple",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//src/main/java/net/starlark/java/eval",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_java_configuration_codec",
    srcs = ["NativeJavaConfigurationCodec.java"],
    deps = [
        ":native_analysis_object_codecs",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_options",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:core_option_converters",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_factory",
        "//src/main/java/com/google/devtools/build/lib/cmdline",
        "//src/main/java/com/google/devtools/build/lib/collect/nestedset",
        "//src/main/java/com/google/devtools/build/lib/rules/java:java-compilation",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//third_party/java/guava:base",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_build_configuration_value_codec",
    srcs = ["NativeBuildConfigurationValueCodec.java"],
    deps = [
        ":native_analysis_object_codecs",
        "//src/main/java/com/google/devtools/build/lib/actions:action_environment",
        "//src/main/java/com/google/devtools/build/lib/actions:build_configuration_event",
        "//src/main/java/com/google/devtools/build/lib/actions:commandline_limits",
        "//src/main/java/com/google/devtools/build/lib/analysis:platform_configuration",
        "//src/main/java/com/google/devtools/build/lib/analysis:shell_configuration",
        "//src/main/java/com/google/devtools/build/lib/analysis:starlark/starlark_build_settings_details_value",
        "//src/main/java/com/google/devtools/build/lib/analysis:test/coverage_configuration",
        "//src/main/java/com/google/devtools/build/lib/analysis:test/test_configuration",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_configuration",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_option_details",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_options",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:core_options",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:feature_set",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_class_set",
        "//src/main/java/com/google/devtools/build/lib/bazel/rules:bazel_rule_class_provider",
        "//src/main/java/com/google/devtools/build/lib/buildeventstream/proto:build_event_stream_java_proto",
        "//src/main/java/com/google/devtools/build/lib/rules/android",
        "//src/main/java/com/google/devtools/build/lib/rules/apple",
        "//src/main/java/com/google/devtools/build/lib/rules/config",
        "//src/main/java/com/google/devtools/build/lib/rules/cpp",
        "//src/main/java/com/google/devtools/build/lib/rules/java:java-compilation",
        "//src/main/java/com/google/devtools/build/lib/rules/objc",
        "//src/main/java/com/google/devtools/build/lib/rules/proto",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//third_party/java/guava:collect",
        "//third_party/java/protobuf",
    ],
)

java_library(
    name = "native_build_option_details_codec",
    srcs = ["NativeBuildOptionDetailsCodec.java"],
    deps = [
        ":native_build_options_codec",
        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_option_details",
        "//src/main/java/com/google/devtools/build/lib/skyframe/serialization",
        "//third_party/java/protobuf",
    ],
)
