# Architecture and planned milestones

## Layers
- `ui/` — Compose screens and user interaction.
- `conversion/` — pure conversion logic, independent from UI.
- Android Storage Access Framework — selects source ZIP and destination `.mcpack` without broad storage permissions.

## Conversion pipeline
1. Validate archive paths and expanded size.
2. Detect Java resource-pack root and read `pack.mcmeta`.
3. Inventory namespaces and assets.
4. Convert supported texture paths.
5. Generate Bedrock manifest and conversion report.
6. Write `.mcpack` archive.

## Planned milestones
- 0.1 — Android shell, safe ZIP handling, common PNG paths, manifest, report.
- 0.2 — Explicit version profiles and expanded vanilla Java-to-Bedrock texture-name mapping.
- 0.3 — Animated textures (`.mcmeta` to Bedrock flipbook metadata), with in-game fixtures.
- 0.4 — Swim Porter modules evaluation/integration: cubemap, font, particle, animated inventory, compressor. Check each module's dependencies and retain MIT notices.
- 0.5 — Java model/blockstate analysis and Bedrock equivalents where feasible; unsupported cases remain clearly reported.
- 1.0 — Automated regression corpus across representative Java pack versions and current Bedrock release; no “latest” compatibility claim until tested.

## Integration note
Swim Porter is Go. Android integration options to evaluate include gomobile/AAR bindings or a separately maintained Kotlin port of individual algorithms. Do not embed desktop UI code. Verify upstream module-specific dependencies and license notices before copying or linking code.
