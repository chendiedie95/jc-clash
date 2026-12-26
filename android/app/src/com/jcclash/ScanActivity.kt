package com.jcclash

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.Toast

/**
 * 扫码导入：订阅链接与单节点分享码（小火箭分享的二维码）。
 * framework Camera2 取帧 + ZXing 解二维码；扫到就把内容回传给
 * MainActivity，由 ScanImport 分类：订阅链接走订阅导入，单节点码
 * 走扫码节点导入，不合法的给明确提示。不用 CameraX（沙箱无 AndroidX 依赖）。
 */
class ScanActivity : Activity() {
    companion object {
        const val EXTRA_URL = "url"
        private const val REQ_CAMERA = 1
        private const val PREVIEW_W = 640
        private const val PREVIEW_H = 480
    }

    private lateinit var preview: TextureView
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    @Volatile
    private var decoding = false

    @Volatile
    private var done = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleApplier.wrap(ThemeMode.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan)
        preview = findViewById(R.id.scan_preview)
        findViewById<Button>(R.id.btn_scan_cancel).setOnClickListener { finish() }
        if (checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        if (requestCode == REQ_CAMERA) {
            if (grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            ) {
                startCamera()
            } else {
                Toast.makeText(this, "没给相机权限，扫不了码", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun startCamera() {
        bgThread = HandlerThread("scan-bg").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
        if (preview.isAvailable) {
            openCamera()
        } else {
            preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surface: SurfaceTexture,
                    width: Int,
                    height: Int
                ) {
                    openCamera()
                }

                override fun onSurfaceTextureSizeChanged(
                    surface: SurfaceTexture,
                    width: Int,
                    height: Int
                ) {
                }

                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    return true
                }

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    private fun openCamera() {
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        var backId: String? = null
        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
            ) {
                backId = id
                break
            }
        }
        if (backId == null) {
            Toast.makeText(this, "没找到后置相机", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        try {
            manager.openCamera(backId, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) {
                    camera = c
                    startPreview(c)
                }

                override fun onDisconnected(c: CameraDevice) {
                    c.close()
                    camera = null
                }

                override fun onError(c: CameraDevice, error: Int) {
                    c.close()
                    camera = null
                    runOnUiThread {
                        Toast.makeText(this@ScanActivity, "相机打不开", Toast.LENGTH_LONG)
                            .show()
                        finish()
                    }
                }
            }, bgHandler)
        } catch (e: SecurityException) {
            Toast.makeText(this, "没给相机权限，扫不了码", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun startPreview(c: CameraDevice) {
        val texture = preview.surfaceTexture ?: return
        texture.setDefaultBufferSize(PREVIEW_W, PREVIEW_H)
        val previewSurface = Surface(texture)
        reader = ImageReader.newInstance(PREVIEW_W, PREVIEW_H, ImageFormat.YUV_420_888, 2)
        reader!!.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (done || decoding) return@setOnImageAvailableListener
                decoding = true
                val plane = image.planes[0]
                val buf = plane.buffer
                val rowStride = plane.rowStride
                // Y 平面行距可能大于宽，按行拷成紧凑数组再解码
                val yuv = ByteArray(PREVIEW_W * PREVIEW_H)
                if (rowStride == PREVIEW_W) {
                    buf.get(yuv)
                } else {
                    val row = ByteArray(rowStride)
                    for (y in 0 until PREVIEW_H) {
                        buf.get(row)
                        System.arraycopy(row, 0, yuv, y * PREVIEW_W, PREVIEW_W)
                    }
                }
                val text = QrScan.decode(yuv, PREVIEW_W, PREVIEW_H)
                if (text != null) {
                    done = true
                    runOnUiThread {
                        val data = Intent().putExtra(EXTRA_URL, text)
                        setResult(RESULT_OK, data)
                        finish()
                    }
                }
            } catch (e: Exception) {
                // 解码失败就跳过这帧，继续扫
            } finally {
                decoding = false
                image.close()
            }
        }, bgHandler)
        try {
            c.createCaptureSession(
                listOf(previewSurface, reader!!.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        val req = c.createCaptureRequest(
                            CameraDevice.TEMPLATE_PREVIEW
                        ).apply {
                            addTarget(previewSurface)
                            addTarget(reader!!.surface)
                            set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                            )
                        }
                        try {
                            s.setRepeatingRequest(req.build(), null, bgHandler)
                        } catch (e: Exception) {
                            runOnUiThread {
                                Toast.makeText(
                                    this@ScanActivity,
                                    "相机预览启动失败",
                                    Toast.LENGTH_LONG
                                ).show()
                                finish()
                            }
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        runOnUiThread {
                            Toast.makeText(
                                this@ScanActivity,
                                "相机配置失败",
                                Toast.LENGTH_LONG
                            ).show()
                            finish()
                        }
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            Toast.makeText(this, "相机打不开", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            session?.close()
        } catch (ignored: Exception) {
        }
        try {
            camera?.close()
        } catch (ignored: Exception) {
        }
        try {
            reader?.close()
        } catch (ignored: Exception) {
        }
        bgThread?.quitSafely()
    }
}
