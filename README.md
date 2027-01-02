# Sumiri-GameSaveSync（GameSS）
### 关于项目
- 这是一个用与在安卓设备与其他安卓设备之间，或是在Windows/NAS中同步存档的APP
- 项目采用类似与Steam云存档的同步方式，通过对比文件的时间戳、文件大小，哈希值等方式来实现对比上传/同步最新的存档文件
- 项目使用Android Studio开发，下载源码直接导入即可
<p align="left">
  <img src="README/1.png" width="20%" />
  <img src="README/2.png" width="20%" />
  <img src="README/3.png" width="20%" />
  <img src="README/4.png" width="20%" />
</p>

---
### 现已支持
- SMB协议
- WebDav协议

---
### 使用指南
- 共享文件夹名称中如果使用的为整个硬盘（如D:\）那么就填写D或是D$
- 如果是使用文件夹（如GameSave）那么就填写GameSave
- 如果你找不到一些游戏文件夹（比如FCL的.minecraft）可以尝试打开设置中的显示隐藏文件开关
- 在【文件管理】中的「本地文件」列表以及「远端存储」列表中选择需要同步的路径，如何点击右上角添加映射规则即可添加同步规则，规则会使用当前打开的目录作为同步路径。在主页中选择要同步的规则即可开启同步
- 如遇到本地存档损坏/误删，可以在【同步任务管理器】中长按对应任务，选择【修复本地存档】把本地存档修复为远端存档的状态
- 这玩意貌似除了拿来同步存档也可以拿来备份图片之类的东西（真的会有人这样用吗...）
- 电脑端可通过Chromium内核的浏览器使用 [GameSS(网页版)](https://liumarch01.github.io/Sumiri-GameSaveSync-Web/) 进行简单的同步操作
- 介绍视频【[在安卓设备中实现(云)存档同步](https://www.bilibili.com/video/BV1jh486mEdg/?share_source=copy_web&vd_source=fcd9e777114827b00beaa746c11dcfde)】

---
### 注意事项
- 各种系统隐藏文件/文件夹 以及【manifest.json】(同步时使用的清单) 默认都是隐藏的需要手动开启显示
- 以【.】开头的文件/文件夹 也是默认隐藏，例如文件【.nomedia】和文件夹【.minecraft】
- 空文件夹不会被同步，需要手动复制或者在文件夹中添加内容

---
### 相关链接
- **=====安卓最新版下载连接=====**
- [🔥🔥🔥下载最新版APK🔥🔥🔥](https://github.com/liumarch01/Sumiri-GameSaveSync/releases)
- **=====支持WebDav网盘分享=====**
- [坚果云（免费少量空间与流量，位于中国速度较快）](https://www.jianguoyun.com/)
- [Koofr（免费10G空间，位于欧洲）](https://koofr.eu/)
- [InfiniCloud（免费20G空间，位于日本）](https://infini-cloud.net/)
- **=====适配使用的项目=====**
- [Kirikiroid2（Galgame模拟器）](https://github.com/zeas2/kirikiroid2)
- [krkr2（对高版本安卓适配的Galgame模拟器！）](https://github.com/2468785842/krkr2)
- [FoldCraftLauncher（Minecraft Java版模拟器）](https://github.com/FCL-Team/FoldCraftLauncher)

---
### 努力开发中...
- 英文翻译（已完成约99%）-由DeepSeek翻译，未经过人工审查
- 日语翻译（已完成约99%）-由DeepSeek翻译，未经过人工审查
- 加入一些抽象小玩意~

---
- 2027/01/02 - 00:10