# LineageOS 23.2 multi-template integration

Run from the Android source root with Python 3 and Git. The manifest pins both
LineageOS base commits, source commits and expected Git trees. Only the Sense
provider, enrollment and multi-template changes are packaged, not device setup.

```sh
script=packages/apps/FaceUnlock/integration/integrate.py
python3 "$script" check
# On fresh, detached checkouts only: create local topic branches first.
repo start face-integration frameworks/base packages/apps/Settings
python3 "$script" apply
python3 "$script" verify
```

All modes replay each series against its base using a temporary index. Fetch
missing base objects if your clone is shallow. Unknown revisions and modified
baselines are rejected. Already integrated HEAD trees are skipped; uncommitted
work is not verified. `apply` requires a branch for each pending project and
creates commits with `git am`. Both projects are checked first, but commits are
not atomic across repositories. On interruption inspect `git status`, use
`git am --abort` in the interrupted project if needed, and retry. Do not reapply
legacy snapshots containing these changes. Build FaceUnlock, Settings and
services and test enrollment, authentication and deletion on device separately.
