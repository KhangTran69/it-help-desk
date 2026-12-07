package com.example.helpdesk.service;

import com.example.helpdesk.dto.TicketEditForm;
import com.example.helpdesk.events.TicketEvent;
import com.example.helpdesk.exception.ResourceNotFoundException;
import com.example.helpdesk.exception.TicketEditConflictException;
import com.example.helpdesk.metrics.BusinessMetrics;
import com.example.helpdesk.model.*;
import com.example.helpdesk.repo.TicketCommentRepository;
import com.example.helpdesk.repo.TicketHistoryRepository;
import com.example.helpdesk.repo.TicketRepository;
import com.example.helpdesk.repo.TicketSpecifications;
import com.example.helpdesk.repo.UserRepository;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TicketService {

    /**
     * Valid status transitions. Reopening is always allowed; jumping straight to CLOSED
     * (skipping RESOLVED, which requires notes) is not.
     */
    private static final Map<TicketStatus, Set<TicketStatus>> ALLOWED_TRANSITIONS = Map.of(
            TicketStatus.OPEN,
            EnumSet.of(TicketStatus.IN_PROGRESS, TicketStatus.RESOLVED),
            TicketStatus.IN_PROGRESS,
            EnumSet.of(TicketStatus.OPEN, TicketStatus.RESOLVED),
            TicketStatus.RESOLVED,
            EnumSet.of(TicketStatus.OPEN, TicketStatus.CLOSED),
            TicketStatus.CLOSED,
            EnumSet.of(TicketStatus.OPEN));

    private final TicketRepository tickets;
    private final UserRepository users;
    private final TicketHistoryRepository history;
    private final TicketCommentRepository comments;
    private final ApplicationEventPublisher eventPublisher;
    private final BusinessMetrics businessMetrics;
    private final SlaPolicy slaPolicy;
    private final TicketCacheInvalidator cacheInvalidator;

    @Autowired
    public TicketService(
            TicketRepository tickets,
            UserRepository users,
            TicketHistoryRepository history,
            TicketCommentRepository comments,
            ApplicationEventPublisher eventPublisher,
            BusinessMetrics businessMetrics,
            SlaPolicy slaPolicy,
            TicketCacheInvalidator cacheInvalidator) {
        this.tickets = tickets;
        this.users = users;
        this.history = history;
        this.comments = comments;
        this.eventPublisher = eventPublisher;
        this.businessMetrics = businessMetrics;
        this.slaPolicy = slaPolicy;
        this.cacheInvalidator = cacheInvalidator;
    }

    public Set<TicketStatus> allowedNextStatuses(TicketStatus current) {
        if (current == null) return Set.of();
        return Collections.unmodifiableSet(
                ALLOWED_TRANSITIONS.getOrDefault(current, EnumSet.noneOf(TicketStatus.class)));
    }

    @Transactional(readOnly = true)
    public Page<Ticket> searchPage(
            TicketStatus status,
            Priority priority,
            Category category,
            Long technicianId,
            Boolean unassigned,
            String query,
            boolean resolvedClosed,
            boolean overdue,
            Pageable pageable) {
        User technician = resolveTechnician(technicianId);
        return tickets.findAll(
                TicketSpecifications.withFilters(
                        null,
                        status,
                        priority,
                        category,
                        technician,
                        unassigned,
                        normalizeQuery(query),
                        resolvedClosed,
                        overdue,
                        LocalDateTime.now(ZoneOffset.UTC)),
                pageable);
    }

    private User resolveTechnician(Long technicianId) {
        if (technicianId == null) return null;
        User technician =
                users.findById(technicianId).orElseThrow(() -> new ResourceNotFoundException("Technician not found"));
        if (technician.getRole() != Role.TECHNICIAN)
            throw new IllegalArgumentException("Assignee must be a technician");
        return technician;
    }

    private String normalizeQuery(String query) {
        return query == null || query.isBlank() ? null : query.trim();
    }

    @Transactional
    public Ticket create(Ticket ticket, String username) {
        if (ticket.getPriority() == null) ticket.setPriority(Priority.MEDIUM);
        validateRequired(ticket);
        User reporter =
                users.findByUsername(username).orElseThrow(() -> new ResourceNotFoundException("User not found"));
        ticket.setTitle(ticket.getTitle().trim());
        ticket.setDescription(ticket.getDescription().trim());
        ticket.setReporter(reporter);
        ticket.setStatus(TicketStatus.OPEN);
        slaPolicy.start(ticket);
        Ticket saved = tickets.save(ticket);
        recordHistory(saved, reporter, "CREATED", "Ticket submitted");
        if (businessMetrics != null) businessMetrics.incrementTicketCreated();
        cacheInvalidator.ticketCreated(saved.getPriority());
        return saved;
    }

    private void validateRequired(Ticket ticket) {
        if (ticket.getTitle() == null || ticket.getTitle().isBlank())
            throw new IllegalArgumentException("Title is required");
        if (ticket.getTitle().length() > 160) throw new IllegalArgumentException("Title cannot exceed 160 characters");
        if (ticket.getDescription() == null || ticket.getDescription().isBlank())
            throw new IllegalArgumentException("Description is required");
        if (ticket.getDescription().length() > 2000)
            throw new IllegalArgumentException("Description cannot exceed 2000 characters");
        if (ticket.getCategory() == null) throw new IllegalArgumentException("Category is required");
        if (ticket.getPriority() == null) throw new IllegalArgumentException("Priority is required");
    }

    @Transactional(readOnly = true)
    public Ticket get(Long id) {
        return tickets.findById(id).orElseThrow(() -> new ResourceNotFoundException("Ticket not found: " + id));
    }

    @Transactional(readOnly = true)
    public List<Ticket> findMyTickets(String username) {
        return tickets.findByReporterUsernameOrderByUpdatedAtDesc(username);
    }

    @Transactional(readOnly = true)
    public Page<Ticket> findMyTickets(String username, Pageable pageable) {
        return tickets.findByReporterUsername(username, pageable);
    }

    /** Returns 404 for both missing and non-owned tickets to avoid disclosing another user's records. */
    @Transactional(readOnly = true)
    public Ticket getMyTicket(Long id, String username) {
        return tickets.findByIdAndReporterUsername(id, username)
                .orElseThrow(() -> new ResourceNotFoundException("Ticket not found"));
    }

    @Transactional(readOnly = true)
    public List<TicketHistory> progressHistory(Long id, String username) {
        Ticket ticket = getMyTicket(id, username);
        return history.findByTicketOrderByCreatedAtAsc(ticket).stream()
                .filter(item -> "STATUS_CHANGED".equals(item.getAction()))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<TicketHistory> history(Long id) {
        return history.findByTicketOrderByCreatedAtDesc(get(id));
    }

    @Transactional(readOnly = true)
    public List<TicketComment> publicComments(Long id, String username) {
        return comments.findByTicketAndInternalNoteFalseOrderByCreatedAtAsc(getMyTicket(id, username));
    }

    @Transactional(readOnly = true)
    public Page<TicketComment> publicComments(Long id, String username, Pageable pageable) {
        return comments.findByTicketAndInternalNoteFalse(getMyTicket(id, username), pageable);
    }

    @Transactional(readOnly = true)
    public List<TicketComment> allComments(Long id) {
        return comments.findByTicketOrderByCreatedAtAsc(get(id));
    }

    @Transactional(readOnly = true)
    public Page<TicketComment> allComments(Long id, Pageable pageable) {
        return comments.findByTicket(get(id), pageable);
    }

    @Transactional
    public TicketComment addEmployeeComment(Long id, String username, String content) {
        Ticket ticket = getMyTicket(id, username);
        return addComment(ticket, findUser(username), content, false);
    }

    @Transactional
    public TicketComment addTechnicianComment(Long id, String username, String content, boolean internalNote) {
        Ticket ticket = get(id);
        return addComment(ticket, findTechnician(username), content, internalNote);
    }

    private TicketComment addComment(Ticket ticket, User author, String content, boolean internalNote) {
        if (content == null || content.isBlank()) throw new IllegalArgumentException("Comment cannot be empty");
        if (content.length() > 5000) throw new IllegalArgumentException("Comment cannot exceed 5000 characters");
        TicketComment comment = comments.save(new TicketComment(ticket, author, content.trim(), internalNote));
        ticket.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        tickets.save(ticket);
        history.save(new TicketHistory(
                ticket, author, "COMMENT_ADDED", internalNote ? "Internal note added" : "Comment added"));
        return comment;
    }

    private User findUser(String username) {
        return users.findByUsername(username).orElseThrow(() -> new ResourceNotFoundException("User not found"));
    }

    /** Authors may edit their own comment; the fifteen-minute window is enforced authoritatively here. */
    @Transactional
    public TicketComment editOwnComment(Long ticketId, Long commentId, String username, String content) {
        if (content == null || content.isBlank()) throw new IllegalArgumentException("Comment cannot be empty");
        if (content.length() > 5000) throw new IllegalArgumentException("Comment cannot exceed 5000 characters");
        TicketComment comment = comments.findByIdAndTicketIdAndAuthorUsername(commentId, ticketId, username)
                .orElseThrow(() -> new ResourceNotFoundException("Comment not found"));
        if (!comment.editableBy(findUser(username))) {
            throw new AccessDeniedException("Comments can only be edited for 15 minutes after posting.");
        }
        comment.setContent(content.trim());
        comment.markEdited(LocalDateTime.now(ZoneOffset.UTC));
        return comments.save(comment);
    }

    @Transactional
    public Ticket updateTicket(Long id, TicketEditForm form, String username) {
        validateRequired(form);
        User actor = findTechnician(username);
        Ticket ticket = get(id);
        if (form.getVersion() == null || !Objects.equals(form.getVersion(), ticket.getVersion())) {
            throw new TicketEditConflictException();
        }
        TicketStatus oldStatus = ticket.getStatus();
        Priority oldPriority = ticket.getPriority();
        Long oldTechnicianId = technicianId(ticket);

        saveChange(ticket, actor, "title", ticket.getTitle(), form.getTitle());
        saveChange(ticket, actor, "description", ticket.getDescription(), form.getDescription());
        saveChange(ticket, actor, "category", value(ticket.getCategory()), value(form.getCategory()));
        saveChange(ticket, actor, "priority", value(ticket.getPriority()), value(form.getPriority()));
        slaPolicy.priorityChanged(ticket, form.getPriority());
        ticket.setTitle(form.getTitle().trim());
        ticket.setDescription(form.getDescription().trim());
        ticket.setCategory(form.getCategory());
        ticket.setPriority(form.getPriority());

        if (form.getTechnicianId() != null) assignTo(ticket, actor, form.getTechnicianId());
        if (form.getStatus() != null && form.getStatus() != ticket.getStatus()) {
            updateStatusValue(ticket, actor, form.getStatus(), form.getResolutionNotes());
        } else if (form.getResolutionNotes() != null
                && !Objects.equals(form.getResolutionNotes(), ticket.getResolutionNotes())) {
            if (requiresResolutionNotes(ticket.getStatus())
                    && form.getResolutionNotes().isBlank()) {
                throw new IllegalArgumentException("Resolution notes are required");
            }
            saveChange(ticket, actor, "resolutionNotes", ticket.getResolutionNotes(), form.getResolutionNotes());
            ticket.setResolutionNotes(form.getResolutionNotes().trim());
        }
        ticket.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        Ticket saved = tickets.save(ticket);
        cacheInvalidator.ticketChanged(
                oldStatus, saved.getStatus(), oldPriority, saved.getPriority(), oldTechnicianId, technicianId(saved));
        return saved;
    }

    private void validateRequired(TicketEditForm form) {
        if (form.getTitle() == null || form.getTitle().isBlank())
            throw new IllegalArgumentException("Title is required");
        if (form.getTitle().length() > 160) throw new IllegalArgumentException("Title cannot exceed 160 characters");
        if (form.getDescription() == null || form.getDescription().isBlank())
            throw new IllegalArgumentException("Description is required");
        if (form.getDescription().length() > 2000)
            throw new IllegalArgumentException("Description cannot exceed 2000 characters");
        if (form.getCategory() == null) throw new IllegalArgumentException("Category is required");
        if (form.getPriority() == null) throw new IllegalArgumentException("Priority is required");
    }

    @Transactional
    public void updateStatus(Long id, TicketStatus status, String notes, String username, Long expectedVersion) {
        if (status == null) throw new IllegalArgumentException("Status is required");
        if (requiresResolutionNotes(status) && (notes == null || notes.isBlank())) {
            throw new IllegalArgumentException("Resolution notes are required when resolving or closing a ticket");
        }
        User actor = findTechnician(username);
        Ticket ticket = get(id);
        assertExpectedVersion(ticket, expectedVersion);
        TicketStatus oldStatus = ticket.getStatus();
        updateStatusValue(ticket, actor, status, notes);
        ticket.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        tickets.save(ticket);
        cacheInvalidator.ticketChanged(
                oldStatus, ticket.getStatus(), ticket.getPriority(), ticket.getPriority(), null, null);
    }

    @Transactional
    public void assign(Long id, Long technicianId, String username, Long expectedVersion) {
        User actor = findTechnician(username);
        Ticket ticket = get(id);
        assertExpectedVersion(ticket, expectedVersion);
        Long oldTechnicianId = technicianId(ticket);
        assignTo(ticket, actor, technicianId);
        ticket.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        tickets.save(ticket);
        cacheInvalidator.ticketChanged(
                ticket.getStatus(),
                ticket.getStatus(),
                ticket.getPriority(),
                ticket.getPriority(),
                oldTechnicianId,
                technicianId(ticket));
    }

    private Long technicianId(Ticket ticket) {
        return ticket.getTechnician() == null ? null : ticket.getTechnician().getId();
    }

    private void assertExpectedVersion(Ticket ticket, Long expectedVersion) {
        if (expectedVersion == null || !Objects.equals(expectedVersion, ticket.getVersion())) {
            throw new TicketEditConflictException();
        }
    }

    private void assignTo(Ticket ticket, User actor, Long technicianId) {
        User assignee =
                users.findById(technicianId).orElseThrow(() -> new ResourceNotFoundException("Technician not found"));
        if (assignee.getRole() != Role.TECHNICIAN) throw new IllegalArgumentException("Assignee must be a technician");
        String previous =
                ticket.getTechnician() == null ? null : ticket.getTechnician().getUsername();
        if (!Objects.equals(previous, assignee.getUsername())) {
            ticket.setTechnician(assignee);
            recordHistory(ticket, actor, "ASSIGNED", "Ticket assigned", "technician", previous, assignee.getUsername());
        }
    }

    private void updateStatusValue(Ticket ticket, User actor, TicketStatus status, String notes) {
        if (requiresResolutionNotes(status) && (notes == null || notes.isBlank())) {
            throw new IllegalArgumentException("Resolution notes are required when resolving or closing a ticket");
        }
        TicketStatus previous = ticket.getStatus();
        String cleanNotes = notes == null ? null : notes.trim();
        if (status != previous) {
            if (!allowedNextStatuses(previous).contains(status)) {
                throw new IllegalArgumentException("A ticket cannot move from " + previous + " to " + status
                        + ". Close it through RESOLVED, or reopen it instead.");
            }
            slaPolicy.statusChanged(ticket, previous, status);
            recordHistory(ticket, actor, "STATUS_CHANGED", "Status updated", "status", value(previous), value(status));
            if (status == TicketStatus.RESOLVED && businessMetrics != null) {
                businessMetrics.incrementTicketResolved();
            } else if (status == TicketStatus.CLOSED && businessMetrics != null) {
                businessMetrics.incrementTicketClosed();
            }
        }
        if (cleanNotes != null && !Objects.equals(cleanNotes, ticket.getResolutionNotes())) {
            saveChange(ticket, actor, "resolutionNotes", ticket.getResolutionNotes(), cleanNotes);
        }
        ticket.setStatus(status);
        if (cleanNotes != null) ticket.setResolutionNotes(cleanNotes);
    }

    private boolean requiresResolutionNotes(TicketStatus status) {
        return status == TicketStatus.RESOLVED || status == TicketStatus.CLOSED;
    }

    private User findTechnician(String username) {
        User user = users.findByUsername(username).orElseThrow(() -> new ResourceNotFoundException("User not found"));
        if (user.getRole() != Role.TECHNICIAN) throw new AccessDeniedException("Only technicians can manage tickets");
        return user;
    }

    private void saveChange(Ticket ticket, User actor, String field, String oldValue, String newValue) {
        if (!Objects.equals(oldValue, newValue)) {
            recordHistory(ticket, actor, "FIELD_CHANGED", "Ticket field updated", field, oldValue, newValue);
        }
    }

    private void recordHistory(Ticket ticket, User actor, String action, String details) {
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new TicketEvent(this, ticket, actor, action, details));
        } else {
            history.save(new TicketHistory(ticket, actor, action, details));
        }
    }

    private void recordHistory(
            Ticket ticket, User actor, String action, String details, String field, String previous, String next) {
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new TicketEvent(this, ticket, actor, action, details, field, previous, next));
        } else {
            history.save(new TicketHistory(ticket, actor, action, details, field, previous, next));
        }
    }

    private String value(Object value) {
        return value == null ? null : value.toString();
    }

    @Cacheable(cacheNames = "ticketCounts", key = "#status.name()")
    public long count(TicketStatus status) {
        return tickets.countByStatus(status);
    }

    @Cacheable(cacheNames = "dashboardCounters", key = "'highPriority'")
    public long countHighPriority() {
        return tickets.countByPriority(Priority.HIGH);
    }

    @Cacheable(cacheNames = "dashboardCounters", key = "'unassigned'")
    public long countUnassigned() {
        return tickets.countByTechnicianIsNull();
    }

    @Cacheable(cacheNames = "dashboardCounters", key = "'overdue'")
    public long countOverdue() {
        return tickets.countOverdue(LocalDateTime.now(ZoneOffset.UTC));
    }

    @Cacheable(cacheNames = "dashboardCounters", key = "'assigned:' + #technician.id")
    public long countAssignedTo(User technician) {
        return tickets.countByTechnician(technician);
    }

    @Transactional(readOnly = true)
    public List<Ticket> recent(int limit) {
        return tickets.findTop10ByOrderByUpdatedAtDesc().stream().limit(limit).toList();
    }

    @Transactional(readOnly = true)
    public Page<Ticket> getTicketsByReporterPaginated(String username, Pageable pageable) {
        User reporter =
                users.findByUsername(username).orElseThrow(() -> new ResourceNotFoundException("User not found"));
        return tickets.findByReporter(reporter, pageable);
    }
}
