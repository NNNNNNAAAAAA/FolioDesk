# Third-party components

FolioDesk is an independently developed front end for the open-source DocFetcher portable edition. The names below identify compatibility. No endorsement is implied. This repository distributes FolioDesk source code under [EPL-1.0](LICENSE). It does not redistribute the upstream application, Java runtime, third-party libraries, fonts or Windows components.

| Component used at runtime | Role and origin | License information |
| --- | --- | --- |
| DocFetcher 1.1.27, Windows x64 portable | Search and indexing engine. [Official downloads](https://docfetcher.sourceforge.io/download/) · [Upstream source](https://sourceforge.net/p/docfetcher/code/ci/master/tree/) | [DocFetcher EPL licensing guidance](https://sourceforge.net/p/docfetcher/wiki/License/) |
| Apache Lucene 6.6.3 | Index access through the DocFetcher distribution | [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| Apache PDFBox 2.0.35 | Rendering PDF pages locally for OCR | [Project and license](https://pdfbox.apache.org/) · Apache License 2.0 |
| Ansj 5.1.2 and Lucene integration | Optional Chinese tokenization through DocFetcher | See the upstream distribution's `misc/licenses.zip`, including `ansj/LICENSE.txt` (Apache License 2.0), and the applicable notices in each artifact. |
| Java runtime supplied with DocFetcher | Launches the desktop application | See the runtime's `legal` directory for module-specific terms and notices. |
| Windows OCR, Windows PowerShell and system fonts | Optional system services and local display | Supplied separately by Microsoft under the applicable Windows terms. No language packs or fonts are included. |

This table identifies the principal integrations, not every transitive dependency of the portable engine. If you distribute a combined binary package, review each included artifact, its notices, source code availability obligations and applicable redistribution terms. Keep the upstream license files intact. DocFetcher Pro and proprietary editions are outside the scope of this project.

The repository license text is from [SPDX EPL-1.0](https://spdx.org/licenses/EPL-1.0.html).
