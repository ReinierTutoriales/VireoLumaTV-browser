`0.13.3.dat` is a real DAT v6 cache containing the project-owned rule
`||old-cache.test^`. It was generated with `export_cache_fixture.rs` while
Cargo.toml and Cargo.lock still matched `7e8995a0` (adblock 0.13.3), before
updating the engine. It is intentionally kept in the old format.

SHA-256: `58a326bc2b3337ac0c3e4ce7518cb9def4030dc151b553bd2b3db8fabc2466bc`.

The recovery test rejects it with the new engine, rebuilds from the saved rule
text after an HTTP 503, then restores the replacement cache without recompiling.

`0.13.5.dat` is a DAT v8 cache of the same rule, generated with
`export_cache_fixture.rs` and the locked dependencies from `8c953272`.
The Rust integration test rejects DAT v6, v8, v9 and v10 and round-trips DAT v11.

SHA-256: `7de5ac14e70c1add61c1d34a17151831e8795625f272f7b5092f5b22007edc30`.

`0.13.9.dat` contains the same test rule in DAT v9, exported with the lockfile
from `693f2886`. The Android test wraps it in VIRO3 to exercise offline recovery.

SHA-256: `fdf9a3910522416cf1d783282f1959c25901ac0186af88ab2b1b11191c285219`.

`0.13.11.dat` contains the same test rule in DAT v10, exported with the lockfile
from `961ad165`.

SHA-256: `4bd43c1cf294838afdb898623ace0146d391745e3c4def3259c7a36952257ae3`.
