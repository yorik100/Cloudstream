# Flemmix v72: Kotlin compilation fix

Base: v71, itself based on v68.

Fix GitHub Actions :Flemmix:compileDebugKotlin accidental override in FlemmixFicheView.
The Kotlin property `activated` generated a JVM setter `setActivated(Z)V`, conflicting with Android View.setActivated(boolean).
Renamed only the property to `initialGestureConfirmed`, and its single assignment.
No changes to click sequencing, discovery, extraction, diagnostics or other extensions.
Full Gradle build not run locally; confirm in GitHub Actions.
