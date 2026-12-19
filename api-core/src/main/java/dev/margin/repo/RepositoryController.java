package dev.margin.repo;

import java.util.List;
import java.util.UUID;

import dev.margin.repo.RepositoryDtos.AddMemberRequest;
import dev.margin.repo.RepositoryDtos.CreateRepositoryRequest;
import dev.margin.repo.RepositoryDtos.MemberResponse;
import dev.margin.repo.RepositoryDtos.PatchRepositoryRequest;
import dev.margin.repo.RepositoryDtos.RepositoryResponse;
import dev.margin.security.CurrentUser;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/repos")
public class RepositoryController {

    private final RepositoryService repositoryService;
    private final CurrentUser currentUser;

    public RepositoryController(RepositoryService repositoryService, CurrentUser currentUser) {
        this.repositoryService = repositoryService;
        this.currentUser = currentUser;
    }

    @PostMapping
    public ResponseEntity<RepositoryResponse> create(@Valid @RequestBody CreateRepositoryRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(repositoryService.create(currentUser.id(), request));
    }

    @GetMapping
    public List<RepositoryResponse> list() {
        return repositoryService.list(currentUser.id());
    }

    @GetMapping("/{repositoryId}")
    public RepositoryResponse get(@PathVariable UUID repositoryId) {
        return repositoryService.get(currentUser.id(), repositoryId);
    }

    @PatchMapping("/{repositoryId}")
    public RepositoryResponse patch(@PathVariable UUID repositoryId,
                                    @Valid @RequestBody PatchRepositoryRequest request) {
        return repositoryService.patch(currentUser.id(), repositoryId, request);
    }

    @DeleteMapping("/{repositoryId}")
    public ResponseEntity<Void> delete(@PathVariable UUID repositoryId) {
        repositoryService.delete(currentUser.id(), repositoryId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{repositoryId}/members")
    public List<MemberResponse> members(@PathVariable UUID repositoryId) {
        return repositoryService.members(currentUser.id(), repositoryId);
    }

    @PostMapping("/{repositoryId}/members")
    public MemberResponse addMember(@PathVariable UUID repositoryId,
                                    @Valid @RequestBody AddMemberRequest request) {
        return repositoryService.addMember(currentUser.id(), repositoryId, request);
    }

    @DeleteMapping("/{repositoryId}/members/{memberUserId}")
    public ResponseEntity<Void> removeMember(@PathVariable UUID repositoryId,
                                             @PathVariable UUID memberUserId) {
        repositoryService.removeMember(currentUser.id(), repositoryId, memberUserId);
        return ResponseEntity.noContent().build();
    }
}
