# Third-party components

FolioDesk is an independently developed front end for the open-source DocFetcher portable edition. The Windows portable ZIP includes the FolioDesk launcher, compiled FolioDesk classes, an OCR script, corresponding application source, build scripts and documentation. The names below identify compatibility. No endorsement is implied. This repository distributes FolioDesk source code under [EPL-1.0](LICENSE). It does not redistribute the upstream application, Java runtime, third-party libraries, fonts or Windows components.

| Component used at runtime | Role and origin | License information |
| --- | --- | --- |
| DocFetcher 1.1.27, Windows x64 portable | Search and indexing engine. [Official downloads](https://docfetcher.sourceforge.io/download/) · [Upstream source](https://sourceforge.net/p/docfetcher/code/ci/master/tree/) | [DocFetcher EPL licensing guidance](https://sourceforge.net/p/docfetcher/wiki/License/) |
| Apache Lucene 6.6.3 | Candidate lookup, index statistics, file-level updates, stored field compression and integrity checks using Lucene Core supplied with DocFetcher | [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| Apache PDFBox 2.0.35 | Rendering PDF pages for preview and OCR, locating text and producing synthetic test fixtures | [Project and license](https://pdfbox.apache.org/) · Apache License 2.0 |
| Apache POI 3.17 | Local previews of spreadsheets and word processing documents, plus synthetic test fixtures. The DocFetcher distribution supplies the libraries | [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0). See `poi/LICENSE` and the JARs' `META-INF/NOTICE`. |
| PDF-XChange Editor | Optional local viewer launched through [documented command-line arguments](https://help.pdf-xchange.com/pdfxe10/command-line-options_ed.html) | Separately installed proprietary software. No viewer code, installer or SDK is included. |
| Ansj 5.1.2 and Lucene integration | Optional Chinese tokenization through DocFetcher | See the upstream distribution's `misc/licenses.zip`, including `ansj/LICENSE.txt` (Apache License 2.0), and the applicable notices in each artifact. |
| nlp-lang 1.7.7 | Pinyin lookup using the existing `/pinyin.txt` resource inside the engine's `nlp-lang-1.7.7.jar` at runtime | [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0). The upstream JAR contains its license and notice files. The dictionary is not copied into this repository or ZIP. |
| Java Native Access (JNA) 3.2.7 | Windows hotkeys, window activation and read-only NTFS change-journal queries via the existing DocFetcher runtime | See `jna/LICENSE` in the upstream `misc/licenses.zip` and the notices in the JAR. |
| Java runtime supplied with DocFetcher | Launches the desktop application | See the runtime's `legal` directory for module-specific terms and notices. |
| Windows OCR, Windows PowerShell and system fonts | Optional system services and local display | Supplied separately by Microsoft under the applicable Windows terms. No language packs or fonts are included. |

## Portable distribution boundary

The launcher retrieves the publisher's original archive directly on the end user's computer or accepts the same archive locally. The package is pinned to [DocFetcher 1.1.27 Windows x64 portable](https://sourceforge.net/projects/docfetcher/files/docfetcher/1.1.27/DocFetcher-1.1.27-Windows-64bit-Portable.zip/download), SHA-256 `ae76d2070f15f34838ca4dcd60b48506e503cc58e7310dcd4cbed07f27f2dc96`. The runtime is not uploaded to our releases. The launcher retains the upstream distribution's license material, including `misc/licenses.zip`, `jre/legal` and notices inside individual JARs. The release build downloads checksum-pinned PDFBox 2.0.35, JNA 3.2.7 and Lucene Core 6.6.3 from Maven Central for compilation only. These JARs are excluded from the output. The acceptance tools use the libraries already present in the separately obtained engine. Synthetic test documents and search results are generated locally.

FolioDesk source matching the executable is provided in the ZIP under `source/` and in the [public repository](https://github.com/NNNNNNAAAAAA/FolioDesk) at the release tag. The application is provided under the accompanying EPL-1.0, including its warranty disclaimer and limitation of liability. This project makes no warranties on behalf of upstream contributors. The Windows .NET Framework is a system prerequisite.

The optional per-user Windows installer embeds the verified portable ZIP, a FolioDesk uninstaller, an original icon, and the installer source and build instructions. The installed `installer-source` folder includes its EPL-1.0 license. The separate `source` directory corresponds to the portable application. The installer uses the same pinned upstream archive and keeps its license files intact. Neither the engine nor the JRE is embedded in the setup executable.

This table identifies the principal integrations. The portable engine also has transitive dependencies. If you distribute a combined binary package, review each included artifact, its notices, source code availability obligations and applicable redistribution terms. Keep the upstream license files intact. DocFetcher Pro and proprietary editions are outside the scope of this project.

The repository license text is from [SPDX EPL-1.0](https://spdx.org/licenses/EPL-1.0.html).
