load("@rules_java//java:defs.bzl", "java_library")

package(
    default_applicable_licenses = ["//:license"],
    default_visibility = ["//src/test/java:__subpackages__"],
)

java_library(
    name = "mutable_value_read_bridge",
    srcs = ["MutableValueReadBridge.java"],
    visibility = [
        "//src/main/java/com/google/devtools/build/lib/skywalker:__pkg__",
        "//src/test/java:__subpackages__",
    ],
    deps = [
        ":disk_graph",
        "//src/main/java/com/google/devtools/build/lib/skywalker:byte_budget",
        "//src/main/java/com/google/devtools/build/lib/skywalker:completion_store",
        "//src/main/java/com/google/devtools/build/lib/skywalker:mutable_generation_registry",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//third_party/java/guava:concurrent",
        "//third_party/java/jsr305_annotations",
    ],
)

java_library(
    name = "disk_graph",
    srcs = [
        "DiskBackedProcessableGraph.java",
        "ExternalValueRestorationRegistry.java",
    ],
    visibility = [
        "//src/main/java/com/google/devtools/build/lib/skywalker:__pkg__",
        "//src/test/java:__subpackages__",
    ],
    runtime_deps = ["@skywalker_sqlite_jdbc//jar"],
    deps = [
        "//src/main/java/com/google/devtools/build/skyframe",
        "//src/main/java/com/google/devtools/build/skyframe:skyframe-objects",
        "//src/main/java/com/google/devtools/build/skyframe:version",
        "//third_party/java/guava:collect",
        "//third_party/java/guava:concurrent",
        "//third_party/java/jsr305_annotations",
    ],
)
