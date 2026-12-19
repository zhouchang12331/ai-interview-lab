package cn.interviewlab;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.net.URI;
import java.time.Duration;
import jakarta.annotation.PreDestroy;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.services.s3.model.S3Exception;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Component
class ResumeStorage {
    private final S3Client client;
    private final String bucket;

    ResumeStorage(@Value("${app.rustfs.endpoint}") String endpoint,
                  @Value("${app.rustfs.access-key}") String accessKey,
                  @Value("${app.rustfs.secret-key}") String secretKey,
                  @Value("${app.rustfs.bucket}") String bucket) {
        this.client = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(30)))
                .build();
        this.bucket = bucket;
    }

    String extract(MultipartFile file, String filename) {
        String content;
        try {
            if (pdf(filename)) {
                try (var document = Loader.loadPDF(file.getBytes())) {
                    if (document.getNumberOfPages() > 20) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PDF 最多支持 20 页。");
                    }
                    content = new PDFTextStripper().getText(document);
                }
            } else {
                content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.getBytes())).toString();
                if (content.indexOf(0) >= 0) {
                    throw new CharacterCodingException();
                }
            }
        } catch (java.io.IOException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法读取文件，请使用含可选文本的 PDF 或 UTF-8 TXT。");
        }
        content = content.replace("\u0000", "").replace("\uFEFF", "").strip();
        if (content.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未提取到简历文字，请检查是否是扫描版 PDF。");
        }
        int limit = 12000;
        return content.substring(0, content.offsetByCodePoints(0, Math.min(limit, content.codePointCount(0, content.length()))));
    }

    String filename(MultipartFile file) {
        String original = file.getOriginalFilename();
        String name = original == null ? "" : original.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).strip();
        if (name.isEmpty() || name.length() > 255 || name.chars().anyMatch(Character::isISOControl)
                || !(pdf(name) || name.toLowerCase(Locale.ROOT).endsWith(".txt"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请上传 PDF 或 UTF-8 TXT 文件。");
        }
        return name;
    }

    private boolean pdf(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    void put(String id, MultipartFile file, String filename) {
        put(bucket, id, file, pdf(filename) ? "application/pdf" : "text/plain");
    }

    void put(String bucket, String id, MultipartFile file, String contentType) {
        try (InputStream input = file.getInputStream()) {
            ensureBucket(bucket);
            client.putObject(request -> request.bucket(bucket).key(id).contentType(contentType),
                    RequestBody.fromInputStream(input, file.getSize()));
        } catch (Exception error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "文件存储暂不可用，请稍后重试。");
        }
    }

    private void ensureBucket(String bucket) {
        try {
            client.headBucket(request -> request.bucket(bucket));
        } catch (S3Exception missing) {
            if (missing.statusCode() != 404) {
                throw missing;
            }
            try {
                client.createBucket(request -> request.bucket(bucket));
            } catch (S3Exception race) {
                if (race.statusCode() != 409) {
                    throw race;
                }
                client.headBucket(request -> request.bucket(bucket));
            }
        }
    }

    byte[] download(String id) {
        return download(bucket, id);
    }

    byte[] download(String bucket, String id) {
        try {
            return client.getObjectAsBytes(request -> request.bucket(bucket).key(id)).asByteArray();
        } catch (S3Exception error) {
            HttpStatus status = error.statusCode() == 404 ? HttpStatus.NOT_FOUND : HttpStatus.SERVICE_UNAVAILABLE;
            throw new ResponseStatusException(status, "无法读取文件原件。", error);
        } catch (software.amazon.awssdk.core.exception.SdkClientException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "文件存储暂不可用。", error);
        }
    }

    @PreDestroy
    void close() {
        client.close();
    }

    void removeAfterFailedUpload(String id, RuntimeException uploadError) {
        removeAfterFailedUpload(bucket, id, uploadError);
    }

    void removeAfterFailedUpload(String bucket, String id, RuntimeException uploadError) {
        try {
            client.deleteObject(request -> request.bucket(bucket).key(id));
        } catch (Exception cleanupError) {
            uploadError.addSuppressed(cleanupError);
        }
    }
}
