rootProject.name = "sse-compare"

include(
    "common",
    "persistence-jpa",
    "persistence-r2dbc",
    "app-mvc-sseemitter",
    "app-webflux-flow",
    "loadgen",
)
