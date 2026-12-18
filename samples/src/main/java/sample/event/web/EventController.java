package sample.event.web;

import java.time.LocalDate;
import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.event.domain.Event;
import sample.event.service.EventService;

/** イベントの API。Spring Data JDBC のリポジトリを呼ぶサービスを通る */
@RestController
@RequestMapping("/events")
public class EventController {

    private final EventService eventService;

    public EventController(EventService eventService) {
        this.eventService = eventService;
    }

    @GetMapping("/{id}")
    public Event get(@PathVariable long id) {
        return eventService.find(id);
    }

    @GetMapping
    public List<Event> upcoming() {
        return eventService.upcoming();
    }

    @GetMapping("/unsold")
    public List<Event> unsold() {
        return eventService.unsold();
    }

    @PostMapping
    public Event open(@RequestBody Event event) {
        return eventService.open(event);
    }

    @PutMapping("/{id}/date")
    public void reschedule(@PathVariable long id, @RequestParam LocalDate heldOn) {
        eventService.reschedule(id, heldOn);
    }

    @DeleteMapping("/{id}")
    public void cancel(@PathVariable long id) {
        eventService.cancel(id);
    }
}
