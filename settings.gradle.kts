rootProject.name = "firstcert"

include("core", "ct", "app", "bench")

// GPL-3.0-only, unlike the rest; see docs/licences.md. Nothing Apache-2.0 may copy from it.
include("phishing-catcher")
project(":phishing-catcher").projectDir = file("baselines/phishing-catcher")
