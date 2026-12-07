## Summary

- What changed and why?

## Related Issue(s)

- Closes # (if applicable)

## Verification

- [ ] `bash test_all_modules.sh` (or relevant module/Java/Web/Rust tests) passed
- [ ] Java changes remain compatible with Android `minSdkVersion 24` (`-source 1.8 -target 1.8`)
- [ ] Native Rust / C changes target baseline ARMv8.0-A (`-lse`, 0 LSE atomics) and Bionic-only linkage (except `liblse_compat.so` glibc DSO)
- [ ] Relevant module `README.md` updated for any interface, flag, or architecture changes
