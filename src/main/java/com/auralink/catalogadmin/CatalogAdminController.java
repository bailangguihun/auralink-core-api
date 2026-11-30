package com.auralink.catalogadmin;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(value = "/api/v1/admin", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(name = "auralink.catalog-admin.enabled", havingValue = "true")
class CatalogAdminController {
   private final CatalogAdminAccounts accounts;
   private final CatalogAdminImports imports;
   private final CatalogAdminPublication publications;

   CatalogAdminController(CatalogAdminAccounts accounts, CatalogAdminImports imports, CatalogAdminPublication publications) {
      this.accounts = accounts;
      this.imports = imports;
      this.publications = publications;
   }

   record AccountUpdate(String role, Boolean enabled) {}
   record ImportRequest(UUID id, String label, String source, String rights) {}
   record MapRequest(CatalogAdminWorkbook.Mapping mapping, boolean remember, long version) {}
   record ImageChoice(String path, long version) {}
   record PublishRequest(UUID requestId, List<Integer> rows, long version) {}

   @GetMapping("/session")
   CatalogAdminAccounts.Account session(Authentication actor) {
      return accounts.requireAdministrator(actor);
   }

   @GetMapping("/accounts")
   CatalogAdminAccounts.AccountPage accounts(Authentication actor, @RequestParam(defaultValue = "") String q,
                                               @RequestParam(defaultValue = "0") int page) {
      return accounts.search(actor, q, page);
   }

   @PatchMapping("/accounts/{id}")
   CatalogAdminAccounts.Account update(Authentication actor, @PathVariable long id, @RequestBody AccountUpdate update) {
      return accounts.change(actor, id, update.role(), update.enabled());
   }

   @GetMapping("/audit")
   List<CatalogAdminAccounts.Audit> audit(Authentication actor,
                                          @RequestParam(defaultValue = "9223372036854775807") long before) {
      return accounts.history(actor, before);
   }

   @GetMapping("/imports")
   List<CatalogAdminImports.ImportSummary> list(Authentication actor, @RequestParam(defaultValue = "0") int page) {
      return imports.list(actor, page);
   }

   @PostMapping("/imports")
   CatalogAdminImports.ImportSummary create(Authentication actor, @RequestBody ImportRequest request) {
      return imports.create(actor, request.id(), request.label(), request.source(), request.rights());
   }

   @GetMapping("/imports/{id}")
   CatalogAdminImports.Review review(Authentication actor, @PathVariable UUID id) {
      return imports.review(actor, id);
   }

   @PutMapping(value = "/imports/{id}/workbook", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
   CatalogAdminImports.ImportSummary workbook(Authentication actor, @PathVariable UUID id,
                                               @RequestParam String name, HttpServletRequest request) throws IOException {
      return imports.uploadWorkbook(actor, id, name, request.getInputStream());
   }

   @PostMapping(value = "/imports/{id}/images", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
   List<CatalogAdminFiles.FileEntry> images(Authentication actor, @PathVariable UUID id, @RequestParam String path,
                                             HttpServletRequest request) throws IOException {
      return imports.uploadImages(actor, id, path, request.getInputStream());
   }

   @GetMapping(value = "/imports/{id}/image", produces = {MediaType.IMAGE_JPEG_VALUE, MediaType.IMAGE_PNG_VALUE})
   ResponseEntity<FileSystemResource> preview(Authentication actor, @PathVariable UUID id, @RequestParam String path) {
      var file = imports.previewFile(actor, id, path);
      var resource = new FileSystemResource(imports.files.stagedImage(id, file));
      if (!resource.isReadable()) throw CatalogAdminError.storage();
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
         .contentType(MediaType.parseMediaType(file.contentType())).contentLength(file.bytes()).body(resource);
   }

   @PutMapping("/imports/{id}/mapping")
   CatalogAdminImports.ImportSummary mapping(Authentication actor, @PathVariable UUID id, @RequestBody MapRequest request) {
      return imports.map(actor, id, request.mapping(), request.remember(), request.version());
   }

   @PutMapping("/imports/{id}/rows/{row}/image")
   CatalogAdminImports.ImportSummary choose(Authentication actor, @PathVariable UUID id, @PathVariable int row,
                                             @RequestBody ImageChoice request) {
      return imports.choose(actor, id, row, request.path(), request.version());
   }

   @PostMapping("/imports/{id}/publications")
   CatalogAdminImports.Receipt publish(Authentication actor, @PathVariable UUID id, @RequestBody PublishRequest request) {
      return publications.publish(actor, id, request.requestId(), request.rows(), request.version());
   }

   @PostMapping("/imports/{id}/paintings/{painting}/withdraw")
   Map<String, String> withdraw(Authentication actor, @PathVariable UUID id, @PathVariable UUID painting) {
      publications.withdraw(actor, id, painting);
      return Map.of("state", "WITHDRAWN");
   }
}
