# 一. 说明

这里主要调用 auto-pack.sh 这个脚本文件，给它制定的目录，需要包含 original-apks 文件，这里是为base.apk 和 split.**.apk 服务的。

沙箱打包采用直接jar包： container-builder-all.jar 。所以这里会指定 engine.apk 用来合并到所处理的包中。另外，com.dcutils.dynamicmodule.hook.apk 是 engine.apk 的 assets/lspatch/modules/com.dcutils.dynamicmodule.hook.apk，每次包不同，真正的区别在这里，所以理论上每次替换这个 com.dcutils.dynamicmodule.hook.apk 到 engine.apk，然后将 engine.apk 打包到所处理的包中就行了。