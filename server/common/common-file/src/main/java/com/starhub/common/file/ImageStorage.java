package com.starhub.common.file;

import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.common.auth.DefaultCredentialProvider;
import com.aliyun.oss.common.comm.SignVersion;
import com.aliyun.oss.model.CannedAccessControlList;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import org.dromara.x.file.storage.core.FileInfo;
import org.dromara.x.file.storage.core.FileStorageProperties;
import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.core.FileStorageServiceBuilder;
import org.dromara.x.file.storage.core.platform.*;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.env.Environment;

/** Shared image storage. The caller owns media metadata and access checks. */
public final class ImageStorage implements DisposableBean {
    private static final String OSS_PREFIX = "starhub/";
    private final FileStorageService files;
    private final String mode;

    public ImageStorage(Environment env) {
        mode = env.getProperty("STARHUB_STORAGE", "oss");
        var local = new FileStorageProperties.LocalPlusConfig();
        local.setPlatform("local");
        local.setBasePath("");
        local.setDomain("");
        local.setStoragePath(Path.of(env.getProperty("STARHUB_UPLOAD_DIR",".local/uploads"))
                .toAbsolutePath().normalize().toString() + "/");
        var builder = FileStorageServiceBuilder.create(new FileStorageProperties().setDefaultPlatform(mode))
                .setDefaultFileRecorder().setDefaultTikaFactory().setTikaContentTypeDetect()
                .addByteFileWrapperAdapter()
                .addFileStorage(new LocalPlusFileStorage(local));
        if ("oss".equals(mode)) builder.addFileStorage(aliyun(env));
        else if (!"local".equals(mode)) throw new IllegalArgumentException("Unknown storage");
        files = builder.build();
    }

    private static AliyunOssFileStorage aliyun(Environment env) {
        String bucket = env.getRequiredProperty("aliyun.oss.bucket");
        String region = env.getRequiredProperty("aliyun.oss.region");
        if (!region.matches("[a-z0-9-]+")) throw new IllegalArgumentException("Invalid OSS region");
        var credentials = new DefaultCredentialProvider(env.getRequiredProperty("OSS_ACCESS_KEY_ID"),
                env.getRequiredProperty("OSS_ACCESS_KEY_SECRET"));
        var config = new ClientBuilderConfiguration();
        String proxy = env.getProperty("HTTPS_PROXY","");
        if (!proxy.isBlank()) {
            URI uri = URI.create(proxy);
            if ("http".equalsIgnoreCase(uri.getScheme()) && uri.getHost()!=null) {
                config.setProxyHost(uri.getHost());
                config.setProxyPort(uri.getPort()>0 ? uri.getPort() : 80);
            }
        }
        config.setConnectionTimeout(5000);
        config.setSocketTimeout(10000);
        config.setMaxErrorRetry(1);
        config.setSignatureVersion(SignVersion.V4);
        String endpoint = "https://oss-"+region+".aliyuncs.com";
        var platform = new FileStorageProperties.AliyunOssConfig();
        platform.setPlatform("oss");
        platform.setBucketName(bucket);
        platform.setEndPoint(endpoint);
        platform.setDomain("https://"+bucket+".oss-"+region+".aliyuncs.com/");
        platform.setBasePath(OSS_PREFIX);
        // Supply a V4 client to X-File-Storage, including the local HTTPS proxy when configured.
        var factory = new AliyunOssFileStorageClientFactory(platform);
        factory.setClient(OSSClientBuilder.create().endpoint(endpoint).credentialsProvider(credentials)
                .clientConfiguration(config).region(region).build());
        return new AliyunOssFileStorage(platform, factory);
    }

    private static String filename(String id) throws IOException {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IOException("Invalid media id");
        return id + ".jpg";
    }

    public String write(String id, byte[] bytes) throws IOException {
        String name = filename(id);
        try {
            var upload = files.of(bytes, name, "image/jpeg").setSaveFilename(name);
            if ("oss".equals(mode)) upload.setFileAcl(CannedAccessControlList.Private);
            FileInfo saved = upload.upload();
            if (saved == null || !name.equals(saved.getFilename())) throw new IOException("Image upload failed");
            return saved.getPlatform();
        } catch (RuntimeException ex) {
            throw new IOException("Image upload failed",ex);
        }
    }

    public byte[] read(String id, String storage) throws IOException {
        if (!"local".equals(storage) && !mode.equals(storage)) throw new IOException("Storage not enabled");
        FileInfo file = new FileInfo("oss".equals(storage) ? OSS_PREFIX : "", "", filename(id));
        file.setPlatform(storage);
        try {
            return files.download(file).bytes();
        } catch (RuntimeException ex) {
            throw new IOException("Image download failed",ex);
        }
    }

    @Override public void destroy() { files.destroy(); }
}
