package vn.rikkei.helpdesk.ticket;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.rikkei.helpdesk.common.BadRequestException;
import vn.rikkei.helpdesk.common.BusinessException;
import vn.rikkei.helpdesk.common.PageResponse;
import vn.rikkei.helpdesk.common.ResourceNotFoundException;

@Service
@Transactional
public class TicketService {
    static final Map<String, List<String>> CHUYEN = Map.of(
            "OPEN", List.of("IN_PROGRESS"),
            "IN_PROGRESS", List.of("RESOLVED"),
            "RESOLVED", List.of("CLOSED", "IN_PROGRESS"),
            "CLOSED", List.of());

    private static final Map<String, Integer> SLA_HOURS = Map.of(
            "URGENT", 4, "HIGH", 24, "MEDIUM", 72, "LOW", 168);
    private static final List<String> STATUSES = List.of("OPEN", "IN_PROGRESS", "RESOLVED", "CLOSED");
    private static final List<String> PRIORITIES = List.of("LOW", "MEDIUM", "HIGH", "URGENT");

    private final TicketRepository ticketRepository;

    public TicketService(TicketRepository ticketRepository) {
        this.ticketRepository = ticketRepository;
    }

    @Transactional(readOnly = true)
    public PageResponse<TicketResponse> search(String status, String priority, int page, int size) {
        if (page < 0 || size < 1 || size > 50) {
            throw new BadRequestException("page phải >= 0, size từ 1 đến 50");
        }
        String normalizedStatus = status == null ? null : status.toUpperCase(Locale.ROOT);
        String normalizedPriority = priority == null ? null : priority.toUpperCase(Locale.ROOT);
        PageRequest p = PageRequest.of(page, size,
                Sort.by("createdAt").descending().and(Sort.by("id").descending()));
        return PageResponse.from(ticketRepository.search(normalizedStatus, normalizedPriority, p)
                .map(TicketResponse::from));
    }

    @Transactional(readOnly = true)
    public TicketResponse getById(Long id) {
        return TicketResponse.from(tim(id));
    }

    public TicketResponse create(CreateTicketRequest req) {
        Ticket t = new Ticket();
        t.setCustomerEmail(req.customerEmail().trim().toLowerCase(Locale.ROOT));
        t.setSubject(req.subject().trim());
        t.setBody(req.body().trim());
        t.setPriority(req.priority() == null ? "MEDIUM" : req.priority());
        t.setStatus("OPEN");
        t.setCreatedAt(LocalDateTime.now().withNano(0));
        return TicketResponse.from(ticketRepository.save(t));
    }

    public TicketResponse changeStatus(Long id, String moi) {
        Ticket t = tim(id);
        if (!CHUYEN.getOrDefault(t.getStatus(), List.of()).contains(moi)) {
            throw new BusinessException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "Không chuyển được từ " + t.getStatus() + " sang " + moi);
        }
        t.setStatus(moi);
        if (moi.equals("RESOLVED")) {
            t.setResolvedAt(LocalDateTime.now().withNano(0));
        } else if (moi.equals("IN_PROGRESS")) {
            t.setResolvedAt(null);
        }
        return TicketResponse.from(t);
    }

    public TicketResponse assign(Long id, AssignTicketRequest req) {
        Ticket t = tim(id);
        if (!Set.of("OPEN", "IN_PROGRESS").contains(t.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "INVALID_STATE",
                    "Chỉ phân công yêu cầu đang OPEN hoặc IN_PROGRESS");
        }
        t.setAssignee(req.assignee().trim().toLowerCase(Locale.ROOT));
        if ("OPEN".equals(t.getStatus())) {
            t.setStatus("IN_PROGRESS");
        }
        return TicketResponse.from(t);
    }

    @Transactional(readOnly = true)
    public List<SlaBreachResponse> slaBreaches() {
        LocalDateTime now = LocalDateTime.now();
        return ticketRepository.findByStatusIn(List.of("OPEN", "IN_PROGRESS")).stream()
                .map(t -> {
                    long hours = Duration.between(t.getCreatedAt(), now).toHours();
                    int sla = SLA_HOURS.getOrDefault(t.getPriority(), Integer.MAX_VALUE);
                    return new SlaBreachResponse(t.getId(), t.getSubject(), t.getPriority(),
                            t.getStatus(), t.getCreatedAt(), hours, sla);
                })
                .filter(x -> x.hoursOpen() > x.slaHours())
                .sorted(Comparator.comparingLong(SlaBreachResponse::breachHours).reversed()
                        .thenComparing(SlaBreachResponse::id))
                .toList();
    }

    @Transactional(readOnly = true)
    public TicketStatsResponse stats() {
        List<Ticket> all = ticketRepository.findAll();
        Map<String, Long> byStatus = zeroFilledCounts(STATUSES,
                all.stream().collect(Collectors.groupingBy(Ticket::getStatus, Collectors.counting())));
        Map<String, Long> byPriority = zeroFilledCounts(PRIORITIES,
                all.stream().collect(Collectors.groupingBy(Ticket::getPriority, Collectors.counting())));
        return new TicketStatsResponse(all.size(), byStatus, byPriority);
    }

    private Map<String, Long> zeroFilledCounts(List<String> keys, Map<String, Long> counts) {
        Map<String, Long> result = new LinkedHashMap<>();
        keys.forEach(k -> result.put(k, counts.getOrDefault(k, 0L)));
        return result;
    }

    Ticket tim(Long id) {
        return ticketRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy yêu cầu hỗ trợ id=" + id));
    }
}
