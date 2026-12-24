# AutomaticTools Frontend

前端由两个独立项目组成，但统一构建为一个 Nginx 镜像：

- `index`：静态官网和客户端下载页
- `admin`：Vue 3 管理端
- `downloads`：构建镜像时使用的 Windows 和 Android 安装包

## 管理端开发

```sh
cd frontend/admin
npm ci
npm run dev
```

生产构建检查：

```sh
npm run build
```

## 准备客户端下载包

构建前端镜像前必须存在：

- `windows/dist/AutomaticTools.exe`
- `android/app/build/outputs/apk/release/app-release.apk`
- 同一次 `assembleRelease` 生成的 `android/app/build/outputs/apk/release/android-update.json`

Windows：

```powershell
.\frontend\prepare-downloads.bat
```

macOS：

```sh
sh frontend/prepare-downloads.sh
```

脚本会把安装包和 Android 更新信息一起复制到 `frontend/downloads`。这些文件被 Git 忽略。每次发布 Android 新版本请先按[安卓发布说明](../android/README.md#应用内更新)构建正式包。部署后可访问 `https://autumnwind.top/downloads/android-update.json` 检查版本号。

## 构建和推送镜像

Windows：

```powershell
.\frontend\build.bat
.\frontend\push.bat
```

macOS：

```sh
sh frontend/build.sh
sh frontend/push.sh
```

默认镜像为 `wcs19890321/automatictools-frontend:latest`，目标平台为生产服务器使用的 `linux/amd64`。
