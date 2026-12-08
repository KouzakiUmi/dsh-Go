# Alpha4 Root direct patches

These patches are intentionally separate from the rc1 `series` / `targetSets` ledger.

Target: `@deepseek-ai/dsh 0.2.3-alpha.4` with Node `24.22.3` and the existing DSH Go direct preload/native guardian.

Apply inside the target rootfs `/opt/dsh`:

```bash
patch --batch --forward --fuzz=0 -p1 -i 01-alpha4-direct-runtime.diff
patch --batch --forward --fuzz=0 -p1 -i 02-alpha4-direct-guest-paths.diff
install -m644 native-addons.json /opt/dsh-go/direct/native-addons.json
```

Then apply `03-alpha4-bridge-rootfs.diff` from the rootfs root with `patch -p1`. The bridge patch is alpha4-only; rc1 keeps the original bridge and route guard.

Validation performed:

- Both direct patches apply to pristine alpha4 without fuzz and reverse-check cleanly.
- All 12 changed JavaScript files pass Node `24.22.3 --check`.
- Direct preload loads the six expected arm64/glibc addons; only `node-addon-require-builtin` has a new digest.
- Temporary-rootfs tests cover guest/physical path mapping, `.l2s` refusal, directory picker, workspace cwd indexing, sandbox roots, skill roots and PTY cwd mapping.
- Device test: alpha4 direct-chroot starts and serves `127.0.0.1:3081`.

Do not add these patches to the rc1 `targetSets.ohos`; the Root direct patch is Android-only.
