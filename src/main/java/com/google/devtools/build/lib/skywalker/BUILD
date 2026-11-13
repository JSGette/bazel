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
    ],
)
