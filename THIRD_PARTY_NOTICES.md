# Third-party notices

Munia includes the following third-party software.

## Chiron GoRound TC

The Latin webfont subsets are by the Chiron GoRound TC Project Authors and distributed under
the [SIL Open Font License 1.1](apps/desktop/src/brand/fonts/OFL.txt).

## whisper.cpp, llama.cpp and ggml

whisper.cpp is used for built-in speech recognition (through the `whisper-rs` crate, which is
released under the Unlicense). Built-in AI and Qwen3-ASR speech use llama.cpp's `llama-server` (build
b12977, also released as v1.1.1), built from source on macOS and sourced from the upstream Windows Vulkan release on
Windows. Built-in Qwen3-ASR also embeds llama.cpp v1.1.1's
[Qwen3-ASR chat template](https://github.com/ggml-org/llama.cpp/blob/v1.1.1/models/templates/Qwen3-ASR.jinja).
Both projects are released by the ggml authors under the MIT License.

MIT License

Copyright (c) 2023-2024 The ggml authors
Copyright (c) 2023-2026 The ggml authors (llama.cpp)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

## Libraries inside llama-server

`llama-server` includes cpp-httplib (Copyright (c) 2017 yhirose) and JSON for Modern C++
(Copyright (c) 2013-2025 Niels Lohmann), both under the MIT License above.

## ONNX Runtime

Munia includes [ONNX Runtime](https://github.com/microsoft/onnxruntime) (Copyright (c) Microsoft
Corporation) through the `ort` crate, for the speech check. It is under the MIT License above.

## Speech models

Whisper model files downloaded by Quick setup and by Hands-free mode (the base model used for
the wake phrase) come from the whisper.cpp Hugging Face repository
and are released by OpenAI under the MIT License.

The Qwen3-ASR model and audio projector files downloaded by Built-in speech are
Qwen3-ASR-1.7B-HK-Cantonese, Koelony's fine-tune of the Qwen team's Qwen3-ASR-1.7B (a
Q6_K model and Q8_0 projector GGUF from the koelony/Qwen3-ASR-1.7B-Cantonese-HK-GGUF Hugging Face
repository), and Qwen3-ASR-0.6B-HK-Cantonese, Koelony's fine-tune of the Qwen team's
Qwen3-ASR-0.6B (a Q6_K model and Q8_0 projector GGUF from the
koelony/Qwen3-ASR-0.6B-Cantonese-HK-GGUF Hugging Face repository). Earlier releases downloaded
the stock Qwen3-ASR-1.7B. Version 1.2.1 downloaded a Q4_K_M model and Q8_0 projector from
mradermacher's repository, and versions 1.1.3 through 1.2.0 downloaded Q8_0 files from ggml-org's. All of them are released under the Apache License 2.0
(https://www.apache.org/licenses/LICENSE-2.0). They are downloaded, not shipped with Munia.

## AI models

The Qwen3 and Qwen 3.5 model files downloaded by Built-in AI (Qwen3-4B-Instruct-2507 and Qwen3-1.7B
as Q4_K_M, and Qwen3.5-4B as Q4_0, GGUF files from Unsloth's Hugging Face repositories) are released by the Qwen team under
the Apache License 2.0 (https://www.apache.org/licenses/LICENSE-2.0). They are downloaded, not
shipped with Munia.

## Evaluation data

The Cantonese speech evaluation (`evals/speech/yue/`) uses clips from two public sets. The
FLEURS clips (Conneau et al., 2022, https://huggingface.co/datasets/google/fleurs) are released
by Google under the Creative Commons Attribution 4.0 licence
(https://creativecommons.org/licenses/by/4.0/); their transcripts are copied into the manifest
and the audio is downloaded by `npm run eval -- fetch`, not shipped with Munia. The Common Voice
zh-HK clips (Mozilla, https://commonvoice.mozilla.org/) are released under CC0 1.0.

## yaocc and anotheropencc

Munia embeds the AOCC04 model through [yaocc](https://github.com/koelony/yaocc), a fork of [anotheropencc](https://github.com/ming030890/anotheropencc). Training data credits are in [yaocc’s CREDITS.md](https://github.com/koelony/yaocc/blob/main/CREDITS.md).

MIT License

Copyright (c) 2026 ming030890
Copyright (c) 2026 Koelony (modifications)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

## OpenCC dictionaries

Munia embeds [OpenCC](https://github.com/BYVoid/OpenCC) dictionaries through ferrous-opencc. Upstream anotheropencc also used OpenCC dictionary pairs in training. The dictionaries are distributed under the Apache License, Version 2.0.

Apache License
Version 2.0, January 2004
http://www.apache.org/licenses/

TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

1. Definitions.

"License" shall mean the terms and conditions for use, reproduction, and distribution as defined by Sections 1 through 9 of this document.

"Licensor" shall mean the copyright owner or entity authorized by the copyright owner that is granting the License.

"Legal Entity" shall mean the union of the acting entity and all other entities that control, are controlled by, or are under common control with that entity. For the purposes of this definition, "control" means (i) the power, direct or indirect, to cause the direction or management of such entity, whether by contract or otherwise, or (ii) ownership of fifty percent (50%) or more of the outstanding shares, or (iii) beneficial ownership of such entity.

"You" (or "Your") shall mean an individual or Legal Entity exercising permissions granted by this License.

"Source" form shall mean the preferred form for making modifications, including but not limited to software source code, documentation source, and configuration files.

"Object" form shall mean any form resulting from mechanical transformation or translation of a Source form, including but not limited to compiled object code, generated documentation, and conversions to other media types.

"Work" shall mean the work of authorship, whether in Source or Object form, made available under the License, as indicated by a copyright notice that is included in or attached to the work (an example is provided in the Appendix below).

"Derivative Works" shall mean any work, whether in Source or Object form, that is based on (or derived from) the Work and for which the editorial revisions, annotations, elaborations, or other modifications represent, as a whole, an original work of authorship. For the purposes of this License, Derivative Works shall not include works that remain separable from, or merely link (or bind by name) to the interfaces of, the Work and Derivative Works thereof.

"Contribution" shall mean any work of authorship, including the original version of the Work and any modifications or additions to that Work or Derivative Works thereof, that is intentionally submitted to Licensor for inclusion in the Work by the copyright owner or by an individual or Legal Entity authorized to submit on behalf of the copyright owner. For the purposes of this definition, "submitted" means any form of electronic, verbal, or written communication sent to the Licensor or its representatives, including but not limited to communication on electronic mailing lists, source code control systems, and issue tracking systems that are managed by, or on behalf of, the Licensor for the purpose of discussing and improving the Work, but excluding communication that is conspicuously marked or otherwise designated in writing by the copyright owner as "Not a Contribution."

"Contributor" shall mean Licensor and any individual or Legal Entity on behalf of whom a Contribution has been received by Licensor and subsequently incorporated within the Work.

2. Grant of Copyright License. Subject to the terms and conditions of this License, each Contributor hereby grants to You a perpetual, worldwide, non-exclusive, no-charge, royalty-free, irrevocable copyright license to reproduce, prepare Derivative Works of, publicly display, publicly perform, sublicense, and distribute the Work and such Derivative Works in Source or Object form.

3. Grant of Patent License. Subject to the terms and conditions of this License, each Contributor hereby grants to You a perpetual, worldwide, non-exclusive, no-charge, royalty-free, irrevocable (except as stated in this section) patent license to make, have made, use, offer to sell, sell, import, and otherwise transfer the Work, where such license applies only to those patent claims licensable by such Contributor that are necessarily infringed by their Contribution(s) alone or by combination of their Contribution(s) with the Work to which such Contribution(s) was submitted. If You institute patent litigation against any entity (including a cross-claim or counterclaim in a lawsuit) alleging that the Work or a Contribution incorporated within the Work constitutes direct or contributory patent infringement, then any patent licenses granted to You under this License for that Work shall terminate as of the date such litigation is filed.

4. Redistribution. You may reproduce and distribute copies of the Work or Derivative Works thereof in any medium, with or without modifications, and in Source or Object form, provided that You meet the following conditions:

   1. You must give any other recipients of the Work or Derivative Works a copy of this License; and

   2. You must cause any modified files to carry prominent notices stating that You changed the files; and

   3. You must retain, in the Source form of any Derivative Works that You distribute, all copyright, patent, trademark, and attribution notices from the Source form of the Work, excluding those notices that do not pertain to any part of the Derivative Works; and

   4. If the Work includes a "NOTICE" text file as part of its distribution, then any Derivative Works that You distribute must include a readable copy of the attribution notices contained within such NOTICE file, excluding those notices that do not pertain to any part of the Derivative Works, in at least one of the following places: within a NOTICE text file distributed as part of the Derivative Works; within the Source form or documentation, if provided along with the Derivative Works; or, within a display generated by the Derivative Works, if and wherever such third-party notices normally appear. The contents of the NOTICE file are for informational purposes only and do not modify the License. You may add Your own attribution notices within Derivative Works that You distribute, alongside or as an addendum to the NOTICE text from the Work, provided that such additional attribution notices cannot be construed as modifying the License.

You may add Your own copyright statement to Your modifications and may provide additional or different license terms and conditions for use, reproduction, or distribution of Your modifications, or for any such Derivative Works as a whole, provided Your use, reproduction, and distribution of the Work otherwise complies with the conditions stated in this License.

5. Submission of Contributions. Unless You explicitly state otherwise, any Contribution intentionally submitted for inclusion in the Work by You to the Licensor shall be under the terms and conditions of this License, without any additional terms or conditions. Notwithstanding the above, nothing herein shall supersede or modify the terms of any separate license agreement you may have executed with Licensor regarding such Contributions.

6. Trademarks. This License does not grant permission to use the trade names, trademarks, service marks, or product names of the Licensor, except as required for reasonable and customary use in describing the origin of the Work and reproducing the content of the NOTICE file.

7. Disclaimer of Warranty. Unless required by applicable law or agreed to in writing, Licensor provides the Work (and each Contributor provides its Contributions) on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied, including, without limitation, any warranties or conditions of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A PARTICULAR PURPOSE. You are solely responsible for determining the appropriateness of using or redistributing the Work and assume any risks associated with Your exercise of permissions under this License.

8. Limitation of Liability. In no event and under no legal theory, whether in tort (including negligence), contract, or otherwise, unless required by applicable law (such as deliberate and grossly negligent acts) or agreed to in writing, shall any Contributor be liable to You for damages, including any direct, indirect, special, incidental, or consequential damages of any character arising as a result of this License or out of the use or inability to use the Work (including but not limited to damages for loss of goodwill, work stoppage, computer failure or malfunction, or any and all other commercial damages or losses), even if such Contributor has been advised of the possibility of such damages.

9. Accepting Warranty or Additional Liability. While redistributing the Work or Derivative Works thereof, You may choose to offer, and charge a fee for, acceptance of support, warranty, indemnity, or other liability obligations and/or rights consistent with this License. However, in accepting such obligations, You may act only on Your own behalf and on Your sole responsibility, not on behalf of any other Contributor, and only if You agree to indemnify, defend, and hold each Contributor harmless for any liability incurred by, or claims asserted against, such Contributor by reason of your accepting any such warranty or additional liability.

END OF TERMS AND CONDITIONS

## FireRedVAD (FireRedAed mVAD)

- **Source**: https://huggingface.co/FireRedTeam/FireRedVAD
- **License**: Apache License 2.0
- **Usage**: Bundled INT8 ONNX model (`firered_aed_int8.onnx`) and CMVN statistics (`cmvn.json`) for on-device pre-ASR music, singing, and non-speech filtering.
