# Deployed migration fixtures

These are the original V12 reports and V13 demo-access migrations from commit
`7da5843`, before their versions were reused. Keep these fixtures unchanged so
upgrade tests validate the deployed history independently of current file names.

Original Git blob IDs:

- V12: `474988b8a7a145ac8028adb8cfd2d47257fb76fb`
- V13: `5ab3da25b5613c384b95407ccfa2ab4d6e5f76c2`

The integration scenario stages V1-V11, V14 and unchanged V17 with these frozen fixtures and
tests upgrades from deployed V12, V13, V14 and V17 databases. It verifies original
checksums, preserved report data, final access grants and a no-op second startup.
