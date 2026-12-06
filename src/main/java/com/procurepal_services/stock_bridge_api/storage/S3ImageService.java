package com.procurepal_services.stock_bridge_api.storage;

import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.tenant.TenantContext;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CommonPrefix;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Never lets an S3 problem propagate as an exception to a caller - every
 * failure mode (unconfigured, bad input, the SDK call itself failing) comes
 * back as a UploadResult.failure(...) so callers (ProductManagementService)
 * can save the product anyway and surface a warning instead of a 500.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class S3ImageService {

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp");
    private static final Set<String> ALLOWED_CONTENT_TYPES =
            Set.of("image/jpeg", "image/png", "image/webp");
    private static final long MAX_FILE_SIZE_BYTES = 5L * 1024 * 1024;

    /**
     * Everything for demos lives under {@code demo/} (owner, 2026-12-03: "maybe we should even have a demo path
     * in the images on s3"): the sample pictures every demo shares, and each visitor demo's own folder.
     */
    static final String SAMPLE_FOLDER = "demo/sample/";
    static final String VISITOR_FOLDER = "demo/visitors/";

    private final AwsProperties awsProperties;
    private final S3Client s3Client;
    private final ClientRepository clientRepository;

    @PostConstruct
    void logConfigurationStatus() {
        if (!isConfigured()) {
            log.warn("S3 is not configured (app.aws region/s3.bucket-name/access-key-id/secret-access-key "
                    + "must all be set) - product image uploads will be skipped and reported as a warning "
                    + "until this is fixed.");
        }
    }

    public boolean isConfigured() {
        return awsProperties.isConfigured();
    }

    public UploadResult uploadProductImage(MultipartFile file) {
        return upload(file, "products");
    }

    /**
     * A company's own logo (PURCHASE_ORDER_PLAN.md section 3.6). Same checks as a product picture
     * (JPG / PNG / WebP, 5 MB), kept under its own folder. A replaced logo is never deleted: an
     * order that was already sent points at the file it was sent with.
     */
    public UploadResult uploadCompanyLogo(MultipartFile file) {
        return upload(file, "company-logos");
    }

    /**
     * A sample product picture every demo shares (TRY_THE_DEMO_PLAN.md), at {@code demo/sample/<name>}: one copy,
     * however many demos are made and deleted. Writing it again writes the same bytes to the same key.
     */
    public UploadResult uploadSampleImage(String fileName, byte[] content, String contentType) {
        return put(normalizedKeyPrefix() + SAMPLE_FOLDER + fileName, content, contentType);
    }

    private UploadResult put(String key, byte[] content, String contentType) {
        if (!isConfigured()) {
            return UploadResult.failure("S3 is not configured");
        }
        try {
            s3Client.putObject(
                    PutObjectRequest.builder()
                            .bucket(awsProperties.s3().bucketName())
                            .key(key)
                            .contentType(contentType)
                            .build(),
                    RequestBody.fromBytes(content));
            return UploadResult.success(buildUrl(key));
        } catch (Exception e) {
            log.warn("S3 upload failed for key {}: {}", key, e.getMessage());
            return UploadResult.failure("Upload failed: " + e.getMessage());
        }
    }

    private UploadResult upload(MultipartFile file, String folder) {
        if (!isConfigured()) {
            return UploadResult.failure("S3 is not configured");
        }

        UploadResult validationFailure = validate(file);
        if (validationFailure != null) {
            return validationFailure;
        }

        UUID tenantId = TenantContext.get();
        if (tenantId == null) {
            return UploadResult.failure("No tenant context set");
        }

        String key = buildObjectKey(companyFolder(tenantId), folder, file.getOriginalFilename());
        try {
            s3Client.putObject(
                    PutObjectRequest.builder()
                            .bucket(awsProperties.s3().bucketName())
                            .key(key)
                            .contentType(file.getContentType())
                            .build(),
                    RequestBody.fromInputStream(file.getInputStream(), file.getSize()));
            return UploadResult.success(buildUrl(key));
        } catch (Exception e) {
            log.warn("S3 upload failed for key {}: {}", key, e.getMessage());
            return UploadResult.failure("Upload failed: " + e.getMessage());
        }
    }

    private UploadResult validate(MultipartFile file) {
        if (file.getSize() > MAX_FILE_SIZE_BYTES) {
            return UploadResult.failure("File exceeds the maximum size of 5MB");
        }
        String extension = extensionOf(file.getOriginalFilename());
        boolean extensionAllowed = extension != null && ALLOWED_EXTENSIONS.contains(extension);
        boolean contentTypeAllowed =
                file.getContentType() != null && ALLOWED_CONTENT_TYPES.contains(file.getContentType());
        if (!extensionAllowed && !contentTypeAllowed) {
            return UploadResult.failure("Unsupported file type - only jpg, jpeg, png, and webp are allowed");
        }
        return null;
    }

    private String extensionOf(String filename) {
        if (filename == null || !filename.contains(".")) {
            return null;
        }
        return filename.substring(filename.lastIndexOf('.') + 1).toLowerCase();
    }

    /**
     * Everything this application writes lives under app.aws.s3.key-prefix, so a
     * single bucket can hold more than one environment (staging and local share
     * one - see DEPLOYMENT.md) without either being able to see the other's
     * objects as bucket-root clutter. The prefix is also the unit the IAM policy
     * for each environment's access key is scoped to, which is what actually
     * keeps them apart; the tenant segment below is what keeps two sellers'
     * images apart within one environment.
     *
     * A blank prefix is allowed and simply writes at the root - that is the
     * unconfigured-but-working case, not an error.
     */
    private String buildObjectKey(String companyFolder, String folder, String originalFilename) {
        return normalizedKeyPrefix() + companyFolder + folder + "/" + UUID.randomUUID() + "-"
                + sanitizeFilename(originalFilename);
    }

    /**
     * Where a company's own uploads go: its id, or for a visitor demo {@code demo/visitors/<id>/}, the folder
     * deleted with the demo ({@link #deleteVisitorFolder}).
     */
    private String companyFolder(UUID clientId) {
        boolean visitorDemo = clientRepository.findVisitorDemoFlagById(clientId).orElse(false);
        return (visitorDemo ? VISITOR_FOLDER : "") + clientId + "/";
    }

    /**
     * Deletes everything a visitor demo uploaded. Safe to repeat; true when the folder is now empty (or there is
     * no S3 to clean), false when S3 refused, so the caller tries again later.
     */
    public boolean deleteVisitorFolder(UUID clientId) {
        if (!isConfigured()) {
            return true;
        }
        String prefix = normalizedKeyPrefix() + VISITOR_FOLDER + clientId + "/";
        try {
            String token = null;
            do {
                ListObjectsV2Response page = s3Client.listObjectsV2(ListObjectsV2Request.builder()
                        .bucket(awsProperties.s3().bucketName()).prefix(prefix).continuationToken(token).build());
                List<ObjectIdentifier> keys = page.contents().stream()
                        .map(S3Object::key).map(key -> ObjectIdentifier.builder().key(key).build()).toList();
                if (!keys.isEmpty()) {
                    s3Client.deleteObjects(DeleteObjectsRequest.builder()
                            .bucket(awsProperties.s3().bucketName())
                            .delete(Delete.builder().objects(keys).quiet(true).build()).build());
                }
                token = page.isTruncated() ? page.nextContinuationToken() : null;
            } while (token != null);
            return true;
        } catch (Exception e) {
            log.warn("Could not empty visitor demo folder {}: {}", prefix, e.getMessage());
            return false;
        }
    }

    /** The companies that have a folder under {@code demo/visitors/}, for the sweep that finds leftovers. */
    public List<UUID> visitorFolders() {
        List<UUID> ids = new ArrayList<>();
        if (!isConfigured()) {
            return ids;
        }
        String prefix = normalizedKeyPrefix() + VISITOR_FOLDER;
        try {
            String token = null;
            do {
                ListObjectsV2Response page = s3Client.listObjectsV2(ListObjectsV2Request.builder()
                        .bucket(awsProperties.s3().bucketName()).prefix(prefix).delimiter("/")
                        .continuationToken(token).build());
                for (CommonPrefix folder : page.commonPrefixes()) {
                    String name = folder.prefix().substring(prefix.length()).replace("/", "");
                    try {
                        ids.add(UUID.fromString(name));
                    } catch (IllegalArgumentException ignored) {
                        // Not one of ours.
                    }
                }
                token = page.isTruncated() ? page.nextContinuationToken() : null;
            } while (token != null);
        } catch (Exception e) {
            log.warn("Could not list visitor demo folders: {}", e.getMessage());
        }
        return ids;
    }

    /** Blank, or exactly one trailing slash and no leading one, whatever was configured. */
    private String normalizedKeyPrefix() {
        String prefix = awsProperties.s3().keyPrefix();
        if (prefix == null) {
            return "";
        }
        String trimmed = prefix.trim().replaceAll("^/+", "").replaceAll("/+$", "");
        return trimmed.isEmpty() ? "" : trimmed + "/";
    }

    private String sanitizeFilename(String filename) {
        String safe = filename == null ? "image" : filename.replaceAll("[^a-zA-Z0-9._-]", "_");
        return safe.length() > 100 ? safe.substring(safe.length() - 100) : safe;
    }

    private String buildUrl(String key) {
        return "https://" + awsProperties.s3().bucketName() + ".s3." + awsProperties.region()
                + ".amazonaws.com/" + key;
    }
}
