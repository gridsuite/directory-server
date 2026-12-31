package org.gridsuite.directory.server.services;

import jakarta.validation.constraints.NotNull;
import lombok.NonNull;
import org.gridsuite.directory.server.dto.ElementAttributes;
import org.gridsuite.directory.server.repository.DirectoryElementRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class SupervisionService {
    private final DirectoryRepositoryService repositoryService;
    private final DirectoryElementRepository directoryElementRepository;

    public SupervisionService(
            DirectoryRepositoryService repositoryService,
            DirectoryElementRepository directoryElementRepository
    ) {
        this.repositoryService = repositoryService;
        this.directoryElementRepository = directoryElementRepository;
    }

    @Transactional(readOnly = true)
    public List<ElementAttributes> getAllElementsByType(@NotNull String type) {
        return directoryElementRepository.findAllByType(type).stream().map(ElementAttributes::toElementAttributes).toList();
    }

    @Transactional(readOnly = true)
    public List<ElementAttributes> getUnmodifiedElementsByType(@NotNull String type, @NonNull Duration duration) {
        if (duration.isNegative() || duration.isZero()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "duration must be strictly positive");
        }
        Instant threshold = Instant.now().minus(duration);
        return directoryElementRepository.findAllByTypeAndLastModificationDateBeforeOrderByLastModificationDateAsc(type, threshold).stream().map(ElementAttributes::toElementAttributes).toList();
    }

    // delete all directory elements without checking owner
    public void deleteElementsByIds(List<UUID> uuids) {
        repositoryService.deleteElements(uuids);
    }

    @Transactional
    public void reindexElements() {
        repositoryService.reindexElements();
    }
}
