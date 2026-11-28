# ARCHITECTURE_LOCKS

Rules in this file do not change without an explicit user decision. When a debug experiment disagrees with a rule, the rule wins and the experiment is removed or gated harder.

## 1. Pivot projection is locked to 10 m

The shipped pivot is `PivotModel.HandheldBodySwivel`:

```kotlin
PivotModel(leverArmMeters = 0.35f, sceneDistanceMeters = 10f)
```

Proof: tag `v0.0.6-beta`, commit `33d49a0`, `PivotModel.kt` line 70. Every device profile (`DEFAULT`, `SAMSUNG_S21`, `SAMSUNG_S23`) uses this model. `SphereDeviceProfile.forDevice()` leaves it untouched in release.

Do not set the scene distance to `3f` or `3.5f` again. A short scene distance amplifies the lever arm and pushes nearby furniture toward the lens. It produced panoramas where the table appeared in front of objects and duplicated across seams. Debug builds use `10f` as well, so debug and release can be compared fairly. Current final value: `DEBUG_SCENE_DISTANCE_METERS = 10f` (commit `f298c59`).
