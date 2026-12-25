package br.com.lumilivre.api.dto.book;

import java.util.UUID;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class BookGroupedResponse {

    private UUID id;
    private String isbn;
    private String title;
    private String author;
    private String publisher;
    private Long copyCount;
}
