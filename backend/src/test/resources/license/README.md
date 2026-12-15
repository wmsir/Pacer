测试专用夹具：`fixture-public.key` 及其对应的授权码由 `tools/license/pacer-license.mjs` 生成，
私钥用完即丢弃，用于证明 Node 签发工具与 Java 校验代码格式互通。它们与正式授权公钥无关，不会打包进发布产物。
